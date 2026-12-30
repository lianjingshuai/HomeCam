package com.ljs.homecam

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ljs.homecam.net.HomeHttpServer
import com.ljs.homecam.viewer.AudioActivity
import com.ljs.homecam.viewer.FilesActivity
import com.ljs.homecam.viewer.LiveActivity
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 控制页面（从主界面悬浮小窗轻点进入的独立页面）：
 *   最上方：电脑端地址卡片（点按设置电脑地址 / 本机设备名称）
 *   下面：手机列表 —— 第一台永远是本机，后面是其他手机
 *   每台手机一张卡片，显示这台手机的全部信息与操作：
 *     电量/充电功率、8 项录制/上传统计、开始/停止视频录制、开始/停止音频录制、切换前后摄像头、
 *     实时画面、实时音频、本地缓存、云端缓存
 *   - 本机：直接读本地服务状态并直接控制
 *   - 其他手机：约每 1.5 秒拉一次该手机 /status，连得上就显示实时数据并可通过 /control 远程控制
 */
class ControlActivity : Activity() {
    companion object {
        private const val REMOTE_POLL_INTERVAL_MS = 1500L
        private const val REMOTE_CONNECT_TIMEOUT = 4000
        private const val REMOTE_READ_TIMEOUT = 4000
        private val STAT_LABELS = listOf(
            "本次已录制", "累计已录制", "已录视频", "已录音频",
            "本地待上传", "正在上传中", "上传速度", "上传成功"
        )
    }

    /** 一台手机的最新运行状态（本机由本地状态生成，其他手机从 /status JSON 解析） */
    private data class PhoneStatus(
        val ok: Boolean,
        val recording: Boolean = false,
        val audioOnly: Boolean = false,
        val sessionSec: Long = 0L,
        val cumSec: Long = 0L,
        val videoSeg: Long = 0L,
        val audioSeg: Long = 0L,
        val pendingVideo: Int = 0,
        val pendingAudio: Int = 0,
        val pendingMotion: Int = 0,
        val uploading: Int = 0,
        val uploadBps: Long = 0L,
        val uploadedVideo: Long = 0L,
        val uploadedAudio: Long = 0L,
        val uploadedMotion: Long = 0L,
        val freeBytes: Long = -1L,
        val usedBytes: Long = -1L,
        val cameraFront: Boolean = false,
        val batteryPct: Int = -1,
        val charging: Boolean = false,
        val chargingFull: Boolean = false,
        val chargeW: Double = -1.0,
        val lastError: String = "",
        val uploadStatus: String = "",
        val quality: String = Prefs.QUALITY_STANDARD,
        val motionEnabled: Boolean = true,
        val fetchedAt: Long = 0L
    )

    /** 单台手机卡片的控件引用，用于原位刷新，避免重建卡片导致闪烁 */
    private class CardRefs(
        val folder: String,
        val dev: Devices.Dev,
        val tvStatus: TextView,
        val tvIp: TextView,
        val tvBattery: TextView,
        val tvStats: List<TextView>,
        val tvStorage: TextView,
        val tvErr: TextView,
        val btnVideo: TextView,
        val btnAudio: TextView,
        val btnSwitch: TextView,
        val btnLive: TextView,
        val btnLiveAudio: TextView,
        val btnLocal: TextView,
        val btnCloud: TextView,
        val btnQSaver: TextView,
        val btnQStd: TextView,
        val btnQFhd: TextView,
        val btnMotion: TextView
    )

    private lateinit var txtPcLabel: TextView
    private lateinit var txtPcUrl: TextView
    private lateinit var txtDevMsg: TextView
    private lateinit var devicesContainer: LinearLayout

    private var devices: List<Devices.Dev> = emptyList()
    private var devicesLoading = false
    private var lastDevicesPollAt = 0L
    private var devicesOnline: Boolean? = null
    private var lastDevicesSig = ""

    private val statusMap = HashMap<String, PhoneStatus>()
    private val statusFetching = HashSet<String>()
    private val statusLock = Any()
    private var lastRemotePollAt = 0L
    private val cardRefs = HashMap<String, CardRefs>()

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refreshPage()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_control)
        @Suppress("DEPRECATION")
        try {
            window.statusBarColor = Color.WHITE
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        } catch (_: Exception) {
        }
        txtPcLabel = findViewById(R.id.txtPcLabel)
        txtPcUrl = findViewById(R.id.txtPcUrl)
        txtDevMsg = findViewById(R.id.txtDevMsg)
        devicesContainer = findViewById(R.id.devicesContainer)

        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        findViewById<TextView>(R.id.txtVer).text = "v$verName"
        findViewById<View>(R.id.pcBar).setOnClickListener { showSettingsDialog() }
        findViewById<TextView>(R.id.btnRefresh).setOnClickListener {
            lastRemotePollAt = 0L
            refreshDevices(true)
        }
        findViewById<TextView>(R.id.btnOpLog).setOnClickListener {
            OpLog.flush(this)
            startActivity(Intent(this, OperationLogActivity::class.java))
        }

        // 不显示缓存列表：未连上电脑端前只显示本机，连上后再补全其他手机
        devices = Devices.withSelf(this, emptyList())
        renderDevices()
        refreshDevices(true)
    }

    override fun onResume() {
        super.onResume()
        ui.removeCallbacks(tick)
        ui.post(tick)
        lastRemotePollAt = 0L
        OpLog.flush(this)
        refreshDevices(false)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        super.onDestroy()
    }

    // ---------- 定时刷新 ----------

    private fun refreshPage() {
        val now = System.currentTimeMillis()
        if (now - lastDevicesPollAt > 10000) refreshDevices(false)
        // 本机：直接读本地状态，500ms 刷新一次
        val selfDev = devices.firstOrNull { it.isSelf }
        if (selfDev != null) {
            statusMap[selfDev.folder] = buildSelfStatus()
            updateCard(selfDev)
        }
        // 其他手机：约每 1.5 秒拉一次 /status，连得上就显示实时数据并可控制
        if (now - lastRemotePollAt >= REMOTE_POLL_INTERVAL_MS) {
            lastRemotePollAt = now
            for (dev in devices) {
                if (dev.isSelf) continue
                val cam = dev.camUrl ?: continue
                fetchRemoteStatus(dev, cam)
            }
        }
        updatePcBar()
    }

    private fun updatePcBar() {
        val pc = Prefs.pcUrl(this)
        val label = when {
            pc.isEmpty() -> "电脑端地址（未配置，点此填写）"
            devicesOnline == true -> "电脑端地址 · 已连接（点此修改）"
            devicesOnline == false -> "电脑端地址 · 连不上（点此检查）"
            else -> "电脑端地址（点此修改）"
        }
        if (txtPcLabel.text.toString() != label) txtPcLabel.text = label
        val urlText = if (pc.isEmpty()) "未配置" else pc
        if (txtPcUrl.text.toString() != urlText) txtPcUrl.text = urlText
        txtPcUrl.setTextColor(Color.parseColor(if (pc.isEmpty()) "#E5484D" else "#1A1C1E"))
    }

    // ---------- 本机状态 ----------

    private data class LocalBattery(val pct: Int, val charging: Boolean, val full: Boolean, val watts: Double)

    private fun localBattery(): LocalBattery {
        var pct = -1
        var charging = false
        var full = false
        var watts = -1.0
        try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (p in 0..100) pct = p
            val sticky = try {
                registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            } catch (_: Exception) {
                null
            }
            if (sticky != null) {
                val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val voltageMv = sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                full = status == BatteryManager.BATTERY_STATUS_FULL
                if (charging && voltageMv > 0) {
                    val curUa = try {
                        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                    } catch (_: Exception) {
                        0
                    }
                    if (curUa != 0 && curUa != Int.MIN_VALUE) {
                        val w = kotlin.math.abs(curUa.toDouble()) * voltageMv / 1_000_000_000.0
                        if (w in 0.05..300.0) watts = Math.round(w * 10.0) / 10.0
                    }
                }
            }
        } catch (_: Exception) {
        }
        return LocalBattery(pct, charging, full, watts)
    }

    private fun buildSelfStatus(): PhoneStatus {
        val now = System.currentTimeMillis()
        val rec = CamState.recording
        val sessionSec = if (rec && CamState.sessionStartMs > 0) {
            ((now - CamState.sessionStartMs) / 1000).coerceAtLeast(0)
        } else {
            0L
        }
        val pMs = pendingSegMs(now)
        val cumSec = (Prefs.statRecordMs(this) + pMs) / 1000
        val lc = localCounts()
        val base = getExternalFilesDir(null) ?: filesDir
        val freeBytes = try {
            android.os.StatFs(base.absolutePath).availableBytes
        } catch (_: Exception) {
            0L
        }
        val bat = localBattery()
        return PhoneStatus(
            ok = true,
            recording = rec,
            audioOnly = CamState.audioOnly,
            sessionSec = sessionSec,
            cumSec = cumSec,
            videoSeg = Prefs.statVideoSegments(this),
            audioSeg = Prefs.statAudioSegments(this),
            pendingVideo = lc.video,
            pendingAudio = lc.audio,
            pendingMotion = lc.motion,
            uploading = CamState.uploadingCount,
            uploadBps = CamState.uploadBps,
            uploadedVideo = Prefs.statUploadedVideo(this),
            uploadedAudio = Prefs.statUploadedAudio(this),
            uploadedMotion = Prefs.statUploadedMotion(this),
            freeBytes = freeBytes,
            usedBytes = lc.usedBytes,
            cameraFront = selfCameraFront(),
            batteryPct = bat.pct,
            charging = bat.charging,
            chargingFull = bat.full,
            chargeW = bat.watts,
            lastError = CamState.lastError,
            uploadStatus = CamState.uploadStatus,
            quality = Prefs.videoQuality(this),
            motionEnabled = Prefs.motionEnabled(this),
            fetchedAt = now
        )
    }

    private fun pendingSegMs(now: Long): Long {
        if (!CamState.recording) return 0L
        val st = CamService.instance?.engine?.segmentStartMs ?: 0L
        return if (st > 0) (now - st).coerceAtLeast(0) else 0L
    }

    private data class LocalCounts(val video: Int, val audio: Int, val motion: Int, val usedBytes: Long)

    /** 本地统计：待上传视频/音频/变动画面数量，以及 videos+audio+motion 三个目录的总占用字节数 */
    private fun localCounts(): LocalCounts {
        val base = getExternalFilesDir(null) ?: filesDir
        val vdir = CamService.instance?.videoDir ?: File(base, "videos")
        val adir = CamService.instance?.audioDir ?: File(base, "audio")
        val mdir = CamService.instance?.motionDir ?: File(base, "motion")
        fun scan(dir: File, match: (File) -> Boolean): Pair<Int, Long> {
            val arr = try {
                dir.listFiles()
            } catch (_: Exception) {
                null
            } ?: return Pair(0, 0L)
            var count = 0
            var bytes = 0L
            for (f in arr) {
                if (!f.isFile) continue
                bytes += f.length()
                if (match(f)) count++
            }
            return Pair(count, bytes)
        }
        val (v, vb) = scan(vdir) { it.name.endsWith(".mp4") && !it.name.startsWith(".") }
        val (a, ab) = scan(adir) { it.name.endsWith(".m4a") && !it.name.startsWith(".") }
        val (m, mb) = scan(mdir) { it.name.endsWith(".mp4") && !it.name.startsWith(".") }
        return LocalCounts(v, a, m, vb + ab + mb)
    }

    // ---------- 其他手机状态 ----------

    private fun fetchRemoteStatus(dev: Devices.Dev, cam: String) {
        val key = dev.folder
        synchronized(statusLock) {
            if (statusFetching.contains(key)) return
            statusFetching.add(key)
        }
        Thread({
            var st: PhoneStatus
            var c: HttpURLConnection? = null
            try {
                c = URL(cam + "/status").openConnection() as HttpURLConnection
                c.connectTimeout = REMOTE_CONNECT_TIMEOUT
                c.readTimeout = REMOTE_READ_TIMEOUT
                val code = c.responseCode
                val body = c.inputStream.bufferedReader().use { it.readText() }
                st = if (code == 200) parseStatus(body) else PhoneStatus(ok = false, fetchedAt = System.currentTimeMillis())
            } catch (_: Exception) {
                st = PhoneStatus(ok = false, fetchedAt = System.currentTimeMillis())
            } finally {
                try {
                    c?.disconnect()
                } catch (_: Exception) {
                }
            }
            synchronized(statusLock) { statusFetching.remove(key) }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                statusMap[key] = st
                updateCard(dev)
            }
        }, "hc-status-$key").start()
    }

    private fun parseStatus(body: String): PhoneStatus {
        return try {
            val j = JSONObject(body)
            PhoneStatus(
                ok = true,
                recording = j.optBoolean("recording", false),
                audioOnly = j.optBoolean("audioOnly", false),
                sessionSec = j.optLong("elapsedSec", 0L),
                cumSec = j.optLong("cumSec", 0L),
                videoSeg = j.optLong("videoSegments", 0L),
                audioSeg = j.optLong("audioSegments", 0L),
                pendingVideo = j.optInt("pendingVideo", 0),
                pendingAudio = j.optInt("pendingAudio", 0),
                pendingMotion = j.optInt("pendingMotion", 0),
                uploading = j.optInt("uploadingCount", 0),
                uploadBps = j.optLong("uploadBps", 0L),
                uploadedVideo = j.optLong("uploadedVideo", 0L),
                uploadedAudio = j.optLong("uploadedAudio", 0L),
                uploadedMotion = j.optLong("uploadedMotion", 0L),
                freeBytes = j.optLong("freeBytes", -1L),
                usedBytes = j.optLong("usedBytes", -1L),
                cameraFront = j.optString("camera", "back") == "front",
                batteryPct = j.optInt("battery", -1),
                charging = j.optBoolean("charging", false),
                chargingFull = j.optBoolean("chargingFull", false),
                chargeW = j.optDouble("chargeW", -1.0).let { if (it.isNaN()) -1.0 else it },
                lastError = j.optString("lastError", ""),
                uploadStatus = j.optString("uploadStatus", ""),
                quality = Prefs.normalizeVideoQuality(j.optString("quality", Prefs.QUALITY_STANDARD)),
                motionEnabled = j.optBoolean("motionEnabled", true),
                fetchedAt = System.currentTimeMillis()
            )
        } catch (_: Exception) {
            PhoneStatus(ok = false, fetchedAt = System.currentTimeMillis())
        }
    }

    // ---------- 手机列表 ----------

    /** 从电脑端 /devices 同步手机列表（约每 10 秒一次；点刷新强制）；连不上时不显示缓存列表 */
    private fun refreshDevices(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastDevicesPollAt < 10000) return
        lastDevicesPollAt = now
        if (devicesLoading) return
        val pc = Prefs.pcUrl(this)
        if (pc.isEmpty()) {
            devicesOnline = false
            devices = Devices.withSelf(this, emptyList())
            updateDeviceHeader()
            if (devicesSig() != lastDevicesSig) renderDevices()
            return
        }
        devicesLoading = true
        if (force || devicesOnline == null) {
            if (txtDevMsg.text.toString() != "正在同步电脑端设备列表…") txtDevMsg.text = "正在同步电脑端设备列表…"
        }
        Thread({
            val raw = Devices.fetchRaw(pc)
            runOnUiThread {
                devicesLoading = false
                if (isFinishing) return@runOnUiThread
                if (raw != null) {
                    devicesOnline = true
                    devices = Devices.withSelf(this, Devices.parse(raw, Prefs.deviceId(this)))
                    if (!Prefs.statsCloudBackfilled(this) || !Prefs.statsMotionBackfilled(this)) backfillCloudStatsIfNeeded()
                } else {
                    // 电脑端连不上：不显示上次缓存的手机列表，只保留本机，避免误以为还连着
                    devicesOnline = false
                    devices = Devices.withSelf(this, emptyList())
                }
                updateDeviceHeader()
                // 列表内容没变化时不重建卡片，避免数据闪烁
                if (devicesSig() != lastDevicesSig) renderDevices()
                // 立即拉一次各手机状态
                lastRemotePollAt = 0L
            }
        }, "hc-dev-list").start()
    }

    private fun devicesSig(): String {
        val sb = StringBuilder()
        for (d in devices) {
            sb.append(d.folder).append('|').append(d.name).append('|').append(d.ip).append('|')
                .append(d.port).append('|').append(d.online).append('|').append(d.videoCount)
                .append('|').append(d.audioCount).append('|').append(d.isSelf).append('\n')
        }
        return sb.toString()
    }

    private fun updateDeviceHeader() {
        val pc = Prefs.pcUrl(this)
        updatePcBar()
        val msg = when {
            pc.isEmpty() -> "请先填写电脑的 Tailscale 地址，手机列表会自动汇总到这里"
            devicesOnline == false -> "电脑端连不上，无法获取手机列表（只显示本机）"
            devicesOnline == true -> "共 ${devices.size} 台手机 · 连得上的手机可直接查看与控制"
            else -> "正在同步电脑端设备列表…"
        }
        if (txtDevMsg.text.toString() != msg) txtDevMsg.text = msg
    }

    private fun renderDevices() {
        updateDeviceHeader()
        lastDevicesSig = devicesSig()
        devicesContainer.removeAllViews()
        cardRefs.clear()
        val alive = devices.map { it.folder }.toSet()
        statusMap.keys.retainAll(alive)
        for (dev in devices) buildCard(dev)
        for (dev in devices) updateCard(dev)
    }

    private fun buildCard(dev: Devices.Dev) {
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val dark = Color.parseColor("#1A1C1E")
        val gray = Color.parseColor("#8A8F98")

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(if (dev.isSelf) R.drawable.bg_page_card_self else R.drawable.bg_page_card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        // 第一行：名称 + 本机徽标 + 连接状态（在线时带更新时间）
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = dev.name
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(dark)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (dev.isSelf) {
            head.addView(TextView(this).apply {
                text = "本机"
                textSize = 10.5f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bg_badge_self)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                includeFontPadding = false
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(6)
            })
        }
        val tvStatus = TextView(this).apply {
            text = "… 连接中"
            textSize = 10.5f
            setTextColor(gray)
            setPadding(dp(8), 0, 0, 0)
            setSingleLine(true)
        }
        head.addView(tvStatus)
        card.addView(head)

        // 第二行：电量/充电功率 + Tailscale IP
        val line2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        val tvBattery = TextView(this).apply {
            text = "电量 --"
            textSize = 10.5f
            setTextColor(gray)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        line2.addView(tvBattery, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val tvIp = TextView(this).apply {
            text = dev.ip.ifEmpty { "未上报地址" }
            textSize = 10.5f
            setTextColor(gray)
            setPadding(dp(8), 0, 0, 0)
            setSingleLine(true)
        }
        line2.addView(tvIp)
        card.addView(line2)

        // 8 项统计（2 列 × 4 行：标签在上、数值在下，包在浅灰数据面板里与操作区隔开）
        val statTvs = ArrayList<TextView>(8)
        val statsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_stats_panel)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        for (r in 0 until 4) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val idx = r * 2 + c
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(2), dp(3), dp(4), dp(3))
                }
                cell.addView(TextView(this).apply {
                    text = STAT_LABELS[idx]
                    textSize = 10f
                    setTextColor(gray)
                    setSingleLine(true)
                })
                val vt = TextView(this).apply {
                    text = "—"
                    textSize = 12.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(dark)
                    setPadding(0, dp(1), 0, 0)
                }
                statTvs.add(vt)
                cell.addView(
                    vt,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                )
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            statsPanel.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        card.addView(
            statsPanel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        )

        val tvStorage = TextView(this).apply {
            text = "剩余空间 — · 占用空间 —"
            textSize = 10.5f
            setTextColor(Color.parseColor("#3C4043"))
            setPadding(0, dp(5), 0, 0)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        card.addView(tvStorage)

        val tvErr = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#E5484D"))
            setPadding(0, dp(3), 0, 0)
            visibility = View.GONE
        }
        card.addView(tvErr)

        fun makeFlatButton(text: String, size: Float): TextView = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(dark)
            gravity = android.view.Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            setPadding(0, 0, 0, 0)
        }
        val dividerColor = Color.parseColor("#E6E9EE")

        // 录制画质（三档分段开关）+ 切换摄像头（右半部分按钮）：本机直接改，其他手机通过 /control 远程切换
        val btnQSaver = makeFlatButton("省流量", 10.5f)
        val btnQStd = makeFlatButton("标准", 10.5f)
        val btnQFhd = makeFlatButton("全高清", 10.5f)
        btnQSaver.setTextColor(Color.parseColor("#3C4043"))
        btnQStd.setTextColor(Color.parseColor("#3C4043"))
        btnQFhd.setTextColor(Color.parseColor("#3C4043"))
        val segQuality = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_seg_container)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        segQuality.addView(btnQSaver, LinearLayout.LayoutParams(dp(54), dp(28)))
        segQuality.addView(btnQStd, LinearLayout.LayoutParams(dp(44), dp(28)).apply { marginStart = dp(2) })
        segQuality.addView(btnQFhd, LinearLayout.LayoutParams(dp(56), dp(28)).apply { marginStart = dp(2) })
        val btnSwitch = makeButton("切换为前置摄像头", R.drawable.bg_btn_light, dark, 10.5f) { }
        val rowQuality = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        rowQuality.addView(TextView(this).apply {
            text = "画质"
            textSize = 10.5f
            setTextColor(gray)
            setSingleLine(true)
        })
        rowQuality.addView(
            segQuality,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginStart = dp(4) }
        )
        rowQuality.addView(
            btnSwitch,
            LinearLayout.LayoutParams(0, dp(32), 1f).apply { marginStart = dp(8) }
        )
        card.addView(
            rowQuality,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(7)
            }
        )

        // 画面变动检测开关
        val btnMotion = makeFlatButton("已开启", 10.5f)
        btnMotion.setTypeface(Typeface.DEFAULT_BOLD)
        val rowMotion = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        rowMotion.addView(
            TextView(this).apply {
                text = "画面变动检测"
                textSize = 10.5f
                setTextColor(gray)
                setSingleLine(true)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        rowMotion.addView(btnMotion, LinearLayout.LayoutParams(dp(64), dp(28)))
        card.addView(
            rowMotion,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        )

        // 录制控制（一行两个主按钮：视频录制 + 音频录制）
        val btnVideo = makeButton("开始视频录制", R.drawable.bg_btn_green, Color.WHITE, 12f) { }
        btnVideo.setTypeface(Typeface.DEFAULT_BOLD)
        val btnAudio = makeButton("开始音频录制", R.drawable.bg_btn_green, Color.WHITE, 12f) { }
        btnAudio.setTypeface(Typeface.DEFAULT_BOLD)
        val rowRec = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowRec.addView(btnVideo, LinearLayout.LayoutParams(0, dp(36), 1f))
        rowRec.addView(btnAudio, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(6) })
        card.addView(
            rowRec,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(7)
            }
        )

        // 查看 / 缓存：2×2 面板（中间细分隔线，不再是 4 个独立的大按钮）
        val btnLive = makeFlatButton("实时画面", 12.5f)
        val btnLiveAudio = makeFlatButton("实时音频", 12.5f)
        val btnLocal = makeFlatButton("本地缓存", 12.5f)
        val btnCloud = makeFlatButton("云端缓存", 12.5f)
        val viewGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_grid_container)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        fun gridRow(a: TextView, b: TextView): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            row.addView(a, LinearLayout.LayoutParams(0, dp(37), 1f))
            row.addView(View(this).apply { setBackgroundColor(dividerColor) }, LinearLayout.LayoutParams(dp(1), dp(20)))
            row.addView(b, LinearLayout.LayoutParams(0, dp(37), 1f))
            return row
        }
        viewGrid.addView(gridRow(btnLive, btnLiveAudio))
        viewGrid.addView(
            View(this).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
        )
        viewGrid.addView(gridRow(btnLocal, btnCloud))
        card.addView(
            viewGrid,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(7)
            }
        )

        btnVideo.setOnClickListener { onCardVideoClick(dev) }
        btnAudio.setOnClickListener { onCardAudioClick(dev) }
        btnSwitch.setOnClickListener { onCardSwitchClick(dev) }
        btnLive.setOnClickListener { openLive(dev) }
        btnLiveAudio.setOnClickListener { openLiveAudio(dev) }
        btnLocal.setOnClickListener { openLocalCache(dev) }
        btnCloud.setOnClickListener { openCloudCache(dev) }
        btnQSaver.setOnClickListener { onCardQualityClick(dev, Prefs.QUALITY_SAVER) }
        btnQStd.setOnClickListener { onCardQualityClick(dev, Prefs.QUALITY_STANDARD) }
        btnQFhd.setOnClickListener { onCardQualityClick(dev, Prefs.QUALITY_FHD) }
        btnMotion.setOnClickListener { onCardMotionClick(dev) }

        cardRefs[dev.folder] = CardRefs(
            dev.folder, dev, tvStatus, tvIp, tvBattery, statTvs, tvStorage, tvErr,
            btnVideo, btnAudio, btnSwitch, btnLive, btnLiveAudio, btnLocal, btnCloud,
            btnQSaver, btnQStd, btnQFhd, btnMotion
        )
        devicesContainer.addView(
            card,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        )
    }

    private fun setTextIfChanged(tv: TextView, text: String) {
        if (tv.text.toString() != text) tv.text = text
    }

    private fun setAlphaIfChanged(v: View, alpha: Float) {
        if (v.alpha != alpha) v.alpha = alpha
    }

    private fun applyBgButton(tv: TextView, text: String, bgRes: Int, enabled: Boolean) {
        setTextIfChanged(tv, text)
        if ((tv.tag as? Int) != bgRes) {
            tv.setBackgroundResource(bgRes)
            tv.tag = bgRes
        }
        setAlphaIfChanged(tv, if (enabled) 1f else 0.4f)
    }

    /** 原位刷新单台手机卡片上的全部数据与按钮状态 */
    private fun updateCard(dev: Devices.Dev) {
        val r = cardRefs[dev.folder] ?: return
        val st = statusMap[dev.folder]
        val reachable = dev.isSelf || (st != null && st.ok)
        val live = if (reachable) st?.takeIf { it.ok } else null
        val green = Color.parseColor("#0FA958")
        val gray = Color.parseColor("#8A8F98")
        // 连接状态（在线时附带更新时间，不再单独一行）
        val statusBase: String
        val statusColor: Int
        val showTime: Boolean
        when {
            dev.isSelf -> {
                statusBase = "● 在线 · 本机实时"
                statusColor = green
                showTime = false
            }
            dev.camUrl == null -> {
                statusBase = "○ 未上报地址"
                statusColor = gray
                showTime = false
            }
            st == null -> {
                statusBase = "… 连接中"
                statusColor = gray
                showTime = false
            }
            st.ok -> {
                statusBase = "● 在线"
                statusColor = green
                showTime = true
            }
            else -> {
                statusBase = "○ 连不上"
                statusColor = Color.parseColor("#E5484D")
                showTime = false
            }
        }
        val timeStr = if (showTime && st != null) {
            " · 更新 " + SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(st.fetchedAt))
        } else {
            ""
        }
        setTextIfChanged(r.tvStatus, statusBase + timeStr)
        r.tvStatus.setTextColor(statusColor)
        setTextIfChanged(r.tvIp, dev.ip.ifEmpty { "未上报地址" })
        // 电量
        val batText: String
        val batColor: Int
        if (live != null && live.batteryPct >= 0) {
            batText = batteryDetailText(live.batteryPct, live.charging, live.chargingFull, live.chargeW)
            batColor = batteryColor(live.batteryPct)
        } else if (live != null) {
            batText = batteryText(-1)
            batColor = batteryColor(-1)
        } else {
            batText = "电量 --"
            batColor = batteryColor(-1)
        }
        setTextIfChanged(r.tvBattery, batText)
        r.tvBattery.setTextColor(batColor)
        // 8 项统计
        val vals: List<String>
        if (live != null) {
            val camLabel = when {
                live.audioOnly -> "仅音频"
                live.cameraFront -> "前置"
                else -> "后置"
            }
            vals = listOf(
                if (live.recording) "${HomeHttpServer.fmtDuration(live.sessionSec)}（$camLabel）" else "未录制",
                HomeHttpServer.fmtDuration(live.cumSec),
                "${live.videoSeg} 段",
                "${live.audioSeg} 段",
                "视频${live.pendingVideo}·音频${live.pendingAudio}·变动${live.pendingMotion}",
                "${live.uploading} 个",
                fmtRate(live.uploadBps),
                "视频${live.uploadedVideo}·音频${live.uploadedAudio}·变动${live.uploadedMotion}"
            )
        } else {
            vals = List(8) { "—" }
        }
        for (i in r.tvStats.indices) setTextIfChanged(r.tvStats[i], vals[i])
        // 存储：剩余空间 + 本地缓存占用（videos + audio + motion 三个目录）
        val storageText = if (live == null) {
            "剩余空间 — · 占用空间 —"
        } else {
            val freeStr = if (live.freeBytes >= 0) fmtStorage(live.freeBytes) else "—"
            val usedStr = if (live.usedBytes >= 0) fmtStorage(live.usedBytes) else "—"
            "剩余空间 $freeStr · 占用空间 $usedStr"
        }
        setTextIfChanged(r.tvStorage, storageText)
        // 错误信息
        val errText = if (live != null && live.lastError.isNotEmpty()) "错误：${live.lastError}" else ""
        if (errText.isEmpty()) {
            if (r.tvErr.visibility != View.GONE) r.tvErr.visibility = View.GONE
        } else {
            if (r.tvErr.visibility != View.VISIBLE) r.tvErr.visibility = View.VISIBLE
            setTextIfChanged(r.tvErr, errText)
        }
        // 录制按钮
        val activeAudio = live != null && live.recording && live.audioOnly
        val activeVideo = live != null && live.recording && !live.audioOnly
        val recEnabled = dev.isSelf || reachable
        applyBgButton(
            r.btnVideo,
            if (activeVideo) "停止视频录制" else "开始视频录制",
            if (activeVideo) R.drawable.bg_btn_red else R.drawable.bg_btn_green,
            recEnabled
        )
        applyBgButton(
            r.btnAudio,
            if (activeAudio) "停止音频录制" else "开始音频录制",
            if (activeAudio) R.drawable.bg_btn_red else R.drawable.bg_btn_green,
            recEnabled
        )
        val swEnabled = recEnabled && !activeAudio
        setTextIfChanged(r.btnSwitch, if (camFrontNow(dev, live)) "切换为后置摄像头" else "切换为前置摄像头")
        setAlphaIfChanged(r.btnSwitch, if (swEnabled) 1f else 0.4f)
        // 查看 / 缓存按钮可用状态
        val viewOk = dev.camUrl != null && reachable
        setAlphaIfChanged(r.btnLive, if (viewOk) 1f else 0.4f)
        setAlphaIfChanged(r.btnLiveAudio, if (viewOk) 1f else 0.4f)
        setAlphaIfChanged(r.btnLocal, if (viewOk) 1f else 0.4f)
        val pcOk = Prefs.pcUrl(this).isNotEmpty()
        setAlphaIfChanged(r.btnCloud, if (pcOk) 1f else 0.4f)
        // 录制画质分段开关选中态
        val q = if (dev.isSelf) Prefs.videoQuality(this) else (live?.quality ?: Prefs.QUALITY_STANDARD)
        fun styleQ(btn: TextView, text: String, selected: Boolean) {
            setTextIfChanged(btn, text)
            val bg = if (selected) R.drawable.bg_seg_selected else 0
            if (bg == 0) {
                if (btn.tag != null) {
                    btn.background = null
                    btn.tag = null
                }
            } else if ((btn.tag as? Int) != bg) {
                btn.setBackgroundResource(bg)
                btn.tag = bg
            }
            val color = if (selected) Color.WHITE else Color.parseColor("#3C4043")
            if (btn.currentTextColor != color) btn.setTextColor(color)
            val style = if (selected) Typeface.BOLD else Typeface.NORMAL
            if (btn.typeface?.style != style) btn.setTypeface(Typeface.DEFAULT, style)
            setAlphaIfChanged(btn, if (recEnabled) 1f else 0.4f)
        }
        styleQ(r.btnQSaver, "省流量", q == Prefs.QUALITY_SAVER)
        styleQ(r.btnQStd, "标准", q == Prefs.QUALITY_STANDARD)
        styleQ(r.btnQFhd, "全高清", q == Prefs.QUALITY_FHD)
        // 画面变动检测开关
        val motionUnknown = live == null
        val motionOn = live?.motionEnabled ?: true
        applyBgButton(
            r.btnMotion,
            if (motionUnknown) "—" else if (motionOn) "已开启" else "已关闭",
            if (!motionUnknown && motionOn) R.drawable.bg_btn_green else R.drawable.bg_btn_light,
            recEnabled
        )
        r.btnMotion.setTextColor(
            when {
                motionUnknown -> gray
                motionOn -> Color.WHITE
                else -> Color.parseColor("#3C4043")
            }
        )
    }

    // ---------- 卡片按钮动作 ----------

    /** 本机当前摄像头（有录制引擎时看引擎实际朝向，否则看上次记住的选择） */
    private fun selfCameraFront(): Boolean =
        CamService.instance?.engine?.facingFront ?: Prefs.cameraFront(this)

    private fun camFrontNow(dev: Devices.Dev, live: PhoneStatus?): Boolean =
        if (dev.isSelf) selfCameraFront() else (live?.cameraFront ?: false)

    private fun reachableStatus(dev: Devices.Dev): PhoneStatus? {
        val st = statusMap[dev.folder]
        if (st == null || !st.ok) {
            val msg = when {
                dev.camUrl == null -> "该设备未上报地址，无法控制"
                st == null -> "设备正在连接，请稍候再试"
                else -> "设备连不上，无法控制"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return null
        }
        return st
    }

    /** 操作确认弹窗（自绘白底深色文字，避免系统 AlertDialog 主题文字变白看不见；防误触） */
    private fun confirmAction(message: String, onOk: () -> Unit) {
        try {
            val d = resources.displayMetrics.density
            fun dp(v: Int): Int = (v * d).toInt()
            val dark = Color.parseColor("#1A1C1E")
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_dialog)
                setPadding(dp(18), dp(16), dp(18), dp(14))
            }
            root.addView(TextView(this).apply {
                text = "确认操作"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(dark)
            })
            root.addView(TextView(this).apply {
                text = message
                textSize = 13f
                setTextColor(Color.parseColor("#2B3440"))
                setPadding(0, dp(10), 0, 0)
                setLineSpacing(dp(3).toFloat(), 1f)
            })
            val dlg = Dialog(this)
            dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            dlg.setContentView(root)
            dlg.setCanceledOnTouchOutside(true)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val btnCancel = makeButton("取消", R.drawable.bg_btn_gray, Color.parseColor("#3C4043"), 13f) {
                dlg.dismiss()
            }
            val btnOk = makeButton("确定", R.drawable.bg_btn_green, Color.WHITE, 13f) {
                dlg.dismiss()
                onOk()
            }
            btnOk.setTypeface(Typeface.DEFAULT_BOLD)
            row.addView(btnCancel, LinearLayout.LayoutParams(0, dp(38), 1f))
            row.addView(btnOk, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(8) })
            root.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14)
                }
            )
            dlg.show()
            val dm = resources.displayMetrics
            val w = (dm.widthPixels * 0.86f).toInt()
            root.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST)
            )
            val h = if (root.measuredHeight > 0) root.measuredHeight else LinearLayout.LayoutParams.WRAP_CONTENT
            dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            dlg.window?.setLayout(w, h)
        } catch (_: Exception) {
            onOk()
        }
    }

    private fun onCardVideoClick(dev: Devices.Dev) {
        if (dev.isSelf) {
            val active = recordingActive()
            val label = when {
                active && !CamState.audioOnly -> "停止视频录制"
                active && CamState.audioOnly -> "切换到视频录制"
                else -> "开始视频录制"
            }
            confirmAction("确定对「${dev.name}」执行「$label」吗？") {
                onVideoButton()
                OpLog.log(this@ControlActivity, dev.folder, dev.name, label)
            }
            return
        }
        val st = reachableStatus(dev) ?: return
        val action: String
        val label: String
        when {
            st.recording && !st.audioOnly -> {
                action = "stop"
                label = "停止视频录制"
            }
            st.recording && st.audioOnly -> {
                action = "start_video"
                label = "切换到视频录制"
            }
            else -> {
                action = "start_video"
                label = "开始视频录制"
            }
        }
        confirmAction("确定对「${dev.name}」执行「$label」吗？") {
            sendRemoteControl(dev, action, label)
        }
    }

    private fun onCardAudioClick(dev: Devices.Dev) {
        if (dev.isSelf) {
            val active = recordingActive()
            val label = when {
                active && CamState.audioOnly -> "停止音频录制"
                active && !CamState.audioOnly -> "切换到音频录制"
                else -> "开始音频录制"
            }
            confirmAction("确定对「${dev.name}」执行「$label」吗？") {
                onAudioButton()
                OpLog.log(this@ControlActivity, dev.folder, dev.name, label)
            }
            return
        }
        val st = reachableStatus(dev) ?: return
        val action: String
        val label: String
        when {
            st.recording && st.audioOnly -> {
                action = "stop"
                label = "停止音频录制"
            }
            st.recording && !st.audioOnly -> {
                action = "start_audio"
                label = "切换到音频录制"
            }
            else -> {
                action = "start_audio"
                label = "开始音频录制"
            }
        }
        confirmAction("确定对「${dev.name}」执行「$label」吗？") {
            sendRemoteControl(dev, action, label)
        }
    }

    private fun onCardSwitchClick(dev: Devices.Dev) {
        if (dev.isSelf) {
            if (CamState.audioOnly) {
                Toast.makeText(this, "本机仅音频录制中，无法切换摄像头", Toast.LENGTH_SHORT).show()
            } else {
                val label = if (selfCameraFront()) "切换为后置摄像头" else "切换为前置摄像头"
                confirmAction("确定对「${dev.name}」执行「$label」吗？") {
                    val svc = CamService.instance
                    if (svc != null) {
                        svc.switchCamera()
                    } else {
                        val front = !Prefs.cameraFront(this)
                        Prefs.setCameraFront(this, front)
                        CamState.cameraLabel = if (front) "前置摄像头" else "后置摄像头"
                    }
                    OpLog.log(this@ControlActivity, dev.folder, dev.name, label)
                    val selfDev = devices.firstOrNull { it.isSelf }
                    if (selfDev != null) {
                        statusMap[selfDev.folder] = buildSelfStatus()
                        updateCard(selfDev)
                    }
                }
            }
            return
        }
        val st = reachableStatus(dev) ?: return
        if (st.recording && st.audioOnly) {
            Toast.makeText(this, "该手机仅音频录制中，无法切换摄像头", Toast.LENGTH_SHORT).show()
            return
        }
        val label = if (st.cameraFront) "切换为后置摄像头" else "切换为前置摄像头"
        confirmAction("确定对「${dev.name}」执行「$label」吗？") {
            sendRemoteControl(dev, "switch_camera", label)
        }
    }

    private fun onCardQualityClick(dev: Devices.Dev, q: String) {
        val label = Prefs.videoQualityLabel(q)
        if (dev.isSelf) {
            if (Prefs.videoQuality(this) == q) {
                Toast.makeText(this, "本机已是${label}画质", Toast.LENGTH_SHORT).show()
                return
            }
            Prefs.setVideoQuality(this, q)
            val msg = if (CamState.recording && !CamState.audioOnly) {
                CamService.instance?.applyQualityChange()
                "已切换为${label}画质，正在重启视频流"
            } else {
                "已切换为${label}画质，下次视频录制起生效"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            OpLog.log(this, dev.folder, dev.name, "切换画质为$label")
            val selfDev = devices.firstOrNull { it.isSelf }
            if (selfDev != null) {
                statusMap[selfDev.folder] = buildSelfStatus()
                updateCard(selfDev)
            }
            return
        }
        val st = reachableStatus(dev) ?: return
        if (st.quality == q) {
            Toast.makeText(this, "该手机已是${label}画质", Toast.LENGTH_SHORT).show()
            return
        }
        sendRemoteControl(dev, "set_quality", "切换画质为$label", "&quality=" + URLEncoder.encode(q, "UTF-8"))
    }

    private fun onCardMotionClick(dev: Devices.Dev) {
        val cur = if (dev.isSelf) {
            Prefs.motionEnabled(this)
        } else {
            val st = reachableStatus(dev) ?: return
            st.motionEnabled
        }
        val target = !cur
        val label = if (target) "开启画面变动检测" else "关闭画面变动检测"
        val confirmMsg = if (target) {
            "确定开启「${dev.name}」的画面变动检测？\n开启后画面发生变动时会自动保存变动画面片段。"
        } else {
            "确定关闭「${dev.name}」的画面变动检测？\n关闭后不再保存新的变动画面片段，已有待上传片段仍会继续上传。"
        }
        confirmAction(confirmMsg) {
            if (dev.isSelf) {
                Prefs.setMotionEnabled(this, target)
                CamService.instance?.applyMotionSetting(target)
                Toast.makeText(this, if (target) "已开启画面变动检测" else "已关闭画面变动检测", Toast.LENGTH_SHORT).show()
                OpLog.log(this, dev.folder, dev.name, label)
                val selfDev = devices.firstOrNull { it.isSelf }
                if (selfDev != null) {
                    statusMap[selfDev.folder] = buildSelfStatus()
                    updateCard(selfDev)
                }
            } else {
                sendRemoteControl(dev, "set_motion", label, "&enabled=" + if (target) "1" else "0")
            }
        }
    }

    private fun sendRemoteControl(dev: Devices.Dev, action: String, label: String, extraQuery: String = "") {
        val cam = dev.camUrl ?: return
        Thread({
            var ok = false
            var err = "连接失败"
            var c: HttpURLConnection? = null
            try {
                c = URL(cam + "/control?action=" + URLEncoder.encode(action, "UTF-8") + extraQuery).openConnection() as HttpURLConnection
                c.connectTimeout = 3000
                c.readTimeout = 5000
                val code = c.responseCode
                val body = c.inputStream.bufferedReader().use { it.readText() }
                val j = try {
                    JSONObject(body)
                } catch (_: Exception) {
                    null
                }
                ok = code == 200 && j != null && j.optBoolean("ok", false)
                if (!ok) {
                    val e = j?.optString("error", "") ?: ""
                    err = if (e.isNotEmpty()) e else "HTTP $code"
                }
            } catch (e: Exception) {
                err = e.message ?: "连接失败"
            } finally {
                try {
                    c?.disconnect()
                } catch (_: Exception) {
                }
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (ok) {
                    Toast.makeText(this, "已发送：$label", Toast.LENGTH_SHORT).show()
                    OpLog.log(this@ControlActivity, dev.folder, dev.name, label)
                    // 立刻并稍后再拉一次状态，让按钮/数据及时反映执行结果
                    lastRemotePollAt = 0L
                    ui.postDelayed({ lastRemotePollAt = 0L }, 800)
                } else {
                    Toast.makeText(this, "控制失败：$err", Toast.LENGTH_SHORT).show()
                }
            }
        }, "hc-ctl-${dev.folder}").start()
    }

    private fun canView(dev: Devices.Dev, what: String): Boolean {
        if (dev.camUrl == null) {
            Toast.makeText(this, "该设备未上报地址，无法查看$what", Toast.LENGTH_SHORT).show()
            return false
        }
        if (!dev.isSelf) {
            val st = statusMap[dev.folder]
            if (st == null || !st.ok) {
                Toast.makeText(this, "设备连不上，无法查看$what（云端缓存仍可用）", Toast.LENGTH_SHORT).show()
                return false
            }
        }
        return true
    }

    private fun openLive(dev: Devices.Dev) {
        if (!canView(dev, "实时画面")) return
        OpLog.log(this, dev.folder, dev.name, "查看实时画面")
        startActivity(
            Intent(this, LiveActivity::class.java)
                .putExtra("base", dev.camUrl)
                .putExtra("title", dev.name)
        )
    }

    private fun openLiveAudio(dev: Devices.Dev) {
        if (!canView(dev, "实时音频")) return
        OpLog.log(this, dev.folder, dev.name, "查看实时音频")
        startActivity(
            Intent(this, AudioActivity::class.java)
                .putExtra("base", dev.camUrl)
                .putExtra("title", dev.name)
        )
    }

    private fun openLocalCache(dev: Devices.Dev) {
        if (!canView(dev, "本地缓存")) return
        OpLog.log(this, dev.folder, dev.name, "查看本地缓存")
        startActivity(
            Intent(this, FilesActivity::class.java)
                .putExtra("base", dev.camUrl)
                .putExtra("title", "${dev.name} · 本地缓存")
        )
    }

    private fun openCloudCache(dev: Devices.Dev) {
        val pc = Prefs.pcUrl(this)
        if (pc.isEmpty()) {
            Toast.makeText(this, "请先设置电脑端地址", Toast.LENGTH_SHORT).show()
            showSettingsDialog()
            return
        }
        OpLog.log(this, dev.folder, dev.name, "查看云端缓存")
        startActivity(
            Intent(this, FilesActivity::class.java)
                .putExtra("base", pc)
                .putExtra("device", dev.folder)
                .putExtra("title", "${dev.name} · 云端缓存")
        )
    }

    // ---------- 本机录制控制 ----------

    private fun recordingActive(): Boolean = CamState.recording || CamService.instance?.engine != null

    private fun onVideoButton() {
        if (recordingActive()) {
            if (CamState.audioOnly) switchRecordingModeUi(false) else stopRecordingFromUi()
        } else {
            startRecordingFromUi(false)
        }
    }

    private fun onAudioButton() {
        if (recordingActive()) {
            if (!CamState.audioOnly) switchRecordingModeUi(true) else stopRecordingFromUi()
        } else {
            startRecordingFromUi(true)
        }
    }

    private fun startRecordingFromUi(audioMode: Boolean) {
        Prefs.setRecordMode(this, if (audioMode) "audio" else "video")
        Prefs.setRecordingDesired(this, true)
        if (audioMode) ensurePermsAndStartAudio() else ensurePermsAndStart()
    }

    private fun stopRecordingFromUi() {
        Prefs.setRecordingDesired(this, false)
        val svc = CamService.instance
        if (svc != null) svc.stopRecordingAndKeepUpload() else CamService.stop(this)
    }

    /** 录制中切换模式：先按目标模式申请所需权限（音频→视频需要相机权限），权限就绪后由服务收尾旧模式并开新模式 */
    private fun switchRecordingModeUi(audioMode: Boolean) {
        Prefs.setRecordMode(this, if (audioMode) "audio" else "video")
        Prefs.setRecordingDesired(this, true)
        val svc = CamService.instance
        if (svc?.engine == null) {
            if (audioMode) ensurePermsAndStartAudio() else ensurePermsAndStart()
            return
        }
        if (!audioMode) {
            val miss = missingPerms().filter {
                it == Manifest.permission.CAMERA || it == Manifest.permission.RECORD_AUDIO
            }
            if (miss.isNotEmpty()) {
                requestPermissions(miss.toTypedArray(), 1001)
                return
            }
        }
        svc.switchRecordingMode(audioMode)
    }

    private fun onPermsReady() {
        if (!Prefs.recordingDesired(this)) return
        val wantAudio = Prefs.recordMode(this) == "audio"
        val svc = CamService.instance
        val eng = svc?.engine
        if (svc != null && eng != null) {
            if (eng.isAudioOnly() != wantAudio) svc.switchRecordingMode(wantAudio)
        } else {
            startCamService()
        }
    }

    private fun missingPerms(): List<String> {
        val list = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            list.add(Manifest.permission.CAMERA)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            list.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    private fun missingAudioPerms(): List<String> {
        val list = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            list.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    private fun ensurePermsAndStart() {
        if (!Prefs.recordingDesired(this)) return
        val miss = missingPerms()
        if (miss.isEmpty()) {
            startCamService()
        } else {
            requestPermissions(miss.toTypedArray(), 1001)
        }
    }

    private fun ensurePermsAndStartAudio() {
        if (!Prefs.recordingDesired(this)) return
        val miss = missingAudioPerms()
        if (miss.isEmpty()) {
            startCamService()
        } else {
            requestPermissions(miss.toTypedArray(), 1003)
        }
    }

    private fun startCamService() {
        Prefs.setRecordingDesired(this, true)
        KeepAliveJobService.schedule(this)
        requestIgnoreBatteryOptimization()
        val svc = CamService.instance
        if (svc != null) {
            svc.startRecordingAgain()
        } else {
            CamService.start(this)
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            val i = Intent(
                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:$packageName")
            )
            startActivity(i)
        } catch (_: Exception) {
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val camOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (Prefs.recordMode(this) == "audio") {
            if (micOk) {
                onPermsReady()
            } else {
                Prefs.setRecordingDesired(this, false)
                CamState.lastError = "需要麦克风权限才能音频录制，请重新点「开始音频录制」并授权"
                stopRecordingFromUi()
            }
        } else {
            if (camOk && micOk) {
                onPermsReady()
            } else {
                Prefs.setRecordingDesired(this, false)
                CamState.lastError = "需要相机和麦克风权限才能录制，请重新点「开始视频录制」并授权"
                stopRecordingFromUi()
            }
        }
    }

    // ---------- 统计 / 工具 ----------

    private fun fmtStorage(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1fGB", bytes / 1024.0 / 1024.0 / 1024.0)
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.0fMB", bytes / 1024.0 / 1024.0)
            bytes >= 1024L -> "${bytes / 1024}KB"
            else -> "${bytes}B"
        }
    }

    private fun fmtRate(bps: Long): String {
        return when {
            bps >= 1024L * 1024L -> String.format(Locale.US, "%.2fMB/s", bps / 1024.0 / 1024.0)
            bps >= 1024L -> "${bps / 1024}KB/s"
            bps > 0L -> "${bps}B/s"
            else -> "0KB/s"
        }
    }

    private fun batteryText(pct: Int?): String = when {
        pct == null -> "电量 获取中…"
        pct < 0 -> "电量 --"
        else -> "电量 $pct%"
    }

    private fun batteryDetailText(pct: Int, charging: Boolean, full: Boolean, watts: Double): String {
        val base = "电量 $pct%"
        return when {
            full -> "$base · 已充满"
            charging && watts > 0 -> {
                val wStr = if (watts >= 10.0) String.format(Locale.US, "%.0fW", watts)
                else String.format(Locale.US, "%.1fW", watts)
                "$base · 充电 $wStr"
            }
            charging -> "$base · 充电中"
            else -> base
        }
    }

    private fun batteryColor(pct: Int?): Int = when {
        pct == null || pct < 0 -> Color.parseColor("#9AA0A6")
        pct >= 50 -> Color.parseColor("#0FA958")
        pct >= 20 -> Color.parseColor("#F59E0B")
        else -> Color.parseColor("#E5484D")
    }

    private fun fetchCloudCount(folder: String, type: String): Long {
        var c: HttpURLConnection? = null
        return try {
            val base = Prefs.pcUrl(this)
            if (base.isEmpty()) return -1L
            val url = URL(
                base.trimEnd('/') + "/files?device=" + URLEncoder.encode(folder, "UTF-8") +
                        "&type=" + type + "&limit=1"
            )
            c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 6000
            val code = c.responseCode
            val n = c.getHeaderField("X-Total-Count")?.toLongOrNull() ?: -1L
            if (code == 200 && n >= 0) n else -1L
        } catch (_: Exception) {
            -1L
        } finally {
            try {
                c?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /** 首次配置电脑端后一次性从云端回填视频/音频/变动画面数量（取电脑端对应列表的 X-Total-Count） */
    private fun backfillCloudStatsIfNeeded() {
        val needBase = !Prefs.statsCloudBackfilled(this)
        val needMotion = !Prefs.statsMotionBackfilled(this)
        if (!needBase && !needMotion) return
        if (Prefs.pcUrl(this).isEmpty()) return
        Thread({
            try {
                val folder = Prefs.uploadFolder(this)
                if (needBase) {
                    val cloudV = fetchCloudCount(folder, "video")
                    val cloudA = fetchCloudCount(folder, "audio")
                    if (cloudV >= 0 && cloudA >= 0) {
                        val lc = localCounts()
                        Prefs.backfillStatsFromCloud(this, cloudV, cloudA, lc.video.toLong(), lc.audio.toLong())
                    }
                }
                if (needMotion) {
                    val cloudM = fetchCloudCount(folder, "motion")
                    if (cloudM >= 0) Prefs.backfillMotionFromCloud(this, cloudM)
                }
            } catch (_: Exception) {
            }
        }, "hc-stats-backfill").start()
    }

    // ---------- 通用按钮 ----------

    private fun makeButton(
        text: String,
        bgRes: Int,
        textColor: Int,
        textSize: Float,
        onClick: () -> Unit
    ): TextView {
        val d = resources.displayMetrics.density
        val tv = TextView(this)
        tv.text = text
        tv.textSize = textSize
        tv.setTextColor(textColor)
        tv.gravity = android.view.Gravity.CENTER
        tv.setBackgroundResource(bgRes)
        tv.tag = bgRes
        tv.isClickable = true
        tv.isFocusable = true
        tv.setPadding((5 * d).toInt(), 0, (5 * d).toInt(), 0)
        tv.setOnClickListener { onClick() }
        return tv
    }

    // ---------- 设置弹窗（电脑端地址 + 本机设备名称） ----------

    private fun showSettingsDialog() {
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val dark = Color.parseColor("#1A1C1E")
        val gray = Color.parseColor("#8A8F98")
        val red = Color.parseColor("#E5484D")
        val green = Color.parseColor("#0FA958")
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundResource(R.drawable.bg_dialog)
            clipToOutline = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }
        scroll.addView(
            root,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(TextView(this).apply {
            text = "设置"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(dark)
        })
        root.addView(TextView(this).apply {
            text = "电脑端地址（电脑的 Tailscale IP，默认端口 8090）"
            textSize = 11f
            setTextColor(gray)
            setPadding(0, dp(10), 0, dp(3))
        })
        val etPc = EditText(this).apply {
            hint = "例如 100.64.1.23 或 100.64.1.23:8090"
            textSize = 13f
            setTextColor(dark)
            setHintTextColor(Color.parseColor("#A0A5AD"))
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= 26) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            setText(Prefs.pcUrl(this@ControlActivity))
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_btn_light)
        }
        root.addView(etPc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)))
        root.addView(TextView(this).apply {
            text = "电脑端 HomeCam 客户端主界面会显示「电脑端地址」，填到每台手机上即可；多台手机填同一个地址。"
            textSize = 10f
            setTextColor(gray)
            setPadding(0, dp(3), 0, 0)
        })
        root.addView(TextView(this).apply {
            text = "本机设备名称（显示在电脑端和其他手机上）"
            textSize = 11f
            setTextColor(gray)
            setPadding(0, dp(10), 0, dp(3))
        })
        val etName = EditText(this).apply {
            hint = "例如 Redmi 6"
            textSize = 13f
            setTextColor(dark)
            setHintTextColor(Color.parseColor("#A0A5AD"))
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= 26) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            setText(Prefs.deviceName(this@ControlActivity))
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_btn_light)
        }
        root.addView(etName, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)))
        // 电脑端地址框：只有用户主动点击（或弹窗打开时的默认焦点）才允许编辑。
        // 部分输入法/OEM 系统在空输入框继续按删除键时会把焦点切到上一个输入框（电脑端地址）；
        // 这里拦截非点击的焦点切换并延迟切回设备名称框，同时用 guardField 保证电脑端地址文字不被改动。
        var pcTouched = false
        var pcOwned = false
        var nameFocusedOnce = false
        etPc.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) pcTouched = true
            false
        }
        etName.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                nameFocusedOnce = true
                pcOwned = false
                pcTouched = false
            }
        }
        etPc.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                if (pcTouched) {
                    pcTouched = false
                    pcOwned = true
                } else if (!nameFocusedOnce) {
                    pcOwned = true
                } else {
                    pcOwned = false
                    etPc.post {
                        if (!pcTouched && !pcOwned && etPc.hasFocus()) {
                            etName.requestFocus()
                            etName.setSelection(etName.text.length)
                        }
                    }
                }
            }
        }
        etName.setOnKeyListener { v, keyCode, event ->
            val et = v as EditText
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                val e = et.text
                if (e.isEmpty() || (et.selectionStart == 0 && et.selectionEnd == 0)) {
                    return@setOnKeyListener true
                }
            }
            if (keyCode == KeyEvent.KEYCODE_FORWARD_DEL && et.text.isEmpty()) {
                return@setOnKeyListener true
            }
            false
        }
        fun guardField(et: EditText, editable: () -> Boolean) {
            var last = et.text.toString()
            et.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val cur = s?.toString() ?: ""
                    if (cur == last) return
                    if (et.hasFocus() && editable()) {
                        last = cur
                    } else {
                        et.setText(last)
                        et.setSelection(last.length)
                    }
                }
            })
        }
        guardField(etPc) { pcOwned }
        guardField(etName) { true }
        val tvTest = TextView(this).apply {
            textSize = 11f
            setTextColor(gray)
            setPadding(0, dp(10), 0, 0)
            text = "本机 Tailscale IP：" + (NetInfo.tailscaleIp() ?: "未检测到（请确认已安装并登录 Tailscale）")
        }
        root.addView(tvTest)

        val dlg = Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(scroll)
        dlg.setCanceledOnTouchOutside(true)

        fun pingAsync(url: String, onResult: (Boolean) -> Unit) {
            Thread({
                var ok = false
                var msg: String
                var c: HttpURLConnection? = null
                try {
                    c = URL(url.trimEnd('/') + "/ping").openConnection() as HttpURLConnection
                    c.connectTimeout = 4000
                    c.readTimeout = 4000
                    val code = c.responseCode
                    val body = c.inputStream.bufferedReader().use { it.readText() }
                    ok = code == 200 && body.trim().equals("pong", ignoreCase = true)
                    msg = if (ok) "连接成功 ✓ 电脑端在线" else "连接失败：HTTP $code"
                } catch (e: Exception) {
                    msg = "连接失败：${e.message ?: e.javaClass.simpleName}"
                } finally {
                    try {
                        c?.disconnect()
                    } catch (_: Exception) {
                    }
                }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    tvTest.text = if (ok) msg else "$msg\n请确认电脑端已启动、手机与电脑在同一 Tailscale 账号下"
                    tvTest.setTextColor(if (ok) green else red)
                    onResult(ok)
                }
            }, "hc-ping").start()
        }

        var btnSave: TextView? = null
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnTest = makeButton("测试连接", R.drawable.bg_btn_light, dark, 12.5f) {
            val url = Prefs.normalizePcUrl(etPc.text.toString())
            if (url.isEmpty()) {
                tvTest.text = "请先填写电脑端地址"
                tvTest.setTextColor(red)
            } else {
                tvTest.text = "测试中…"
                tvTest.setTextColor(gray)
                pingAsync(url) { }
            }
        }
        btnSave = makeButton("保存并关闭", R.drawable.bg_btn_green, Color.WHITE, 12.5f) {
            val raw = etPc.text.toString().trim()
            val newUrl = Prefs.normalizePcUrl(raw)
            if (raw.isNotEmpty() && newUrl.isEmpty()) {
                tvTest.text = "电脑端地址格式不对，请填 IP 或 主机名[:端口]"
                tvTest.setTextColor(red)
                return@makeButton
            }
            val oldUrl = Prefs.pcUrl(this)
            val oldName = Prefs.deviceName(this)
            val newName = etName.text.toString().trim()
                .ifEmpty { Build.MODEL?.trim().orEmpty().ifEmpty { "Android" } }
            if (newUrl != oldUrl) {
                Prefs.setServerFolder(this, "")
                Prefs.setDevicesCache(this, "")
                statusMap.clear()
                lastRemotePollAt = 0L
                lastDevicesSig = ""
            }
            if (newName != oldName) Prefs.setServerFolder(this, "")
            Prefs.setPcUrl(this, newUrl)
            Prefs.setDeviceName(this, newName)
            CamService.instance?.kickUpload()
            if (newUrl.isEmpty()) {
                Toast.makeText(this, "已保存（未填写电脑地址）", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
                devices = Devices.withSelf(this, emptyList())
                devicesOnline = false
                renderDevices()
                return@makeButton
            }
            btnSave?.isEnabled = false
            btnSave?.alpha = 0.6f
            tvTest.text = "已保存，正在测试连接…"
            tvTest.setTextColor(gray)
            pingAsync(newUrl) { ok ->
                btnSave?.isEnabled = true
                btnSave?.alpha = 1f
                if (ok) {
                    Toast.makeText(this, "已保存，连接成功", Toast.LENGTH_SHORT).show()
                    dlg.dismiss()
                    refreshDevices(true)
                } else {
                    Toast.makeText(this, "已保存，但暂时连不上电脑端", Toast.LENGTH_SHORT).show()
                    refreshDevices(true)
                }
            }
        }
        btnRow.addView(btnTest, LinearLayout.LayoutParams(0, dp(38), 1f))
        btnRow.addView(
            btnSave,
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(8) }
        )
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        )
        val btnCancel = makeButton("关闭", R.drawable.bg_btn_gray, Color.parseColor("#3C4043"), 12f) {
            dlg.dismiss()
        }
        root.addView(
            btnCancel,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34)).apply { topMargin = dp(6) }
        )

        dlg.show()
        val dm = resources.displayMetrics
        val w = (dm.widthPixels * 0.92f).toInt()
        val maxH = (dm.heightPixels * 0.85f).toInt()
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
        )
        val h = if (scroll.measuredHeight > 0) scroll.measuredHeight.coerceAtMost(maxH) else maxH
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(w, h)
    }
}
