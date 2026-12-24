package com.ljs.homecam

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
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
import java.util.Locale

/**
 * 控制页面（从主界面悬浮小窗轻点进入的独立页面）：
 * 顶部返回/设置/录制状态 + 统计卡片 + 电脑端地址栏 + 录制按钮 + 多手机列表（实时画面/实时音频/本地缓存/云端缓存）
 */
class ControlActivity : Activity() {
    private lateinit var txtStatus: TextView
    private lateinit var txtPcLabel: TextView
    private lateinit var txtPcUrl: TextView
    private lateinit var txtDevMsg: TextView
    private lateinit var errView: TextView
    private lateinit var btnVideo: TextView
    private lateinit var btnAudio: TextView
    private lateinit var btnSwitch: TextView
    private lateinit var cardStats: LinearLayout
    private lateinit var devicesContainer: LinearLayout
    private var statValues: List<TextView> = emptyList()

    private val dlgBatteryViews = LinkedHashMap<String, TextView>()
    private val batteryFetching = HashSet<String>()
    private val batteryLock = Any()
    private val batteryCache = HashMap<String, Pair<String, Int>>()
    private var lastDevicesSig = ""
    private var lastBtnState = -1
    private var lastBatteryPollAt = 0L
    private var devices: List<Devices.Dev> = emptyList()
    private var devicesLoading = false
    private var lastDevicesPollAt = 0L
    private var devicesOnline: Boolean? = null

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

        txtStatus = findViewById(R.id.txtStatus)
        txtPcLabel = findViewById(R.id.txtPcLabel)
        txtPcUrl = findViewById(R.id.txtPcUrl)
        txtDevMsg = findViewById(R.id.txtDevMsg)
        errView = findViewById(R.id.errView)
        btnVideo = findViewById(R.id.btnVideo)
        btnAudio = findViewById(R.id.btnAudio)
        btnSwitch = findViewById(R.id.btnSwitch)
        cardStats = findViewById(R.id.cardStats)
        devicesContainer = findViewById(R.id.devicesContainer)

        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        findViewById<TextView>(R.id.txtVer).text = "v$verName"
        findViewById<TextView>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnSettings).setOnClickListener { showSettingsDialog() }
        findViewById<View>(R.id.pcBar).setOnClickListener { showSettingsDialog() }
        findViewById<TextView>(R.id.btnRefresh).setOnClickListener { refreshDevices(true) }
        btnSwitch.setOnClickListener { CamService.instance?.switchCamera() }
        btnVideo.setOnClickListener { onVideoButton() }
        btnAudio.setOnClickListener { onAudioButton() }

        buildStatsCard()
        updateRecordButtons()
        devices = parseCachedDevices()
        renderDevices()
        refreshDevices(true)
    }

    override fun onResume() {
        super.onResume()
        ui.removeCallbacks(tick)
        ui.post(tick)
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

    // ---------- 统计卡片 ----------

    private fun buildStatsCard() {
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val dark = Color.parseColor("#1A1C1E")
        val gray = Color.parseColor("#8A8F98")
        cardStats.removeAllViews()
        val initItems = statsItems()
        val out = ArrayList<TextView>(initItems.size)
        val rows = (initItems.size + 1) / 2
        for (r in 0 until rows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val idx = r * 2 + c
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                }
                if (idx < initItems.size) {
                    cell.addView(TextView(this).apply {
                        text = initItems[idx].first
                        textSize = 10.5f
                        setTextColor(gray)
                    })
                    val tv = TextView(this).apply {
                        text = initItems[idx].second
                        textSize = 13.5f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(dark)
                        setPadding(0, dp(2), 0, 0)
                    }
                    out.add(tv)
                    cell.addView(tv)
                }
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            cardStats.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            if (r < rows - 1) {
                cardStats.addView(
                    View(this).apply { setBackgroundColor(Color.parseColor("#EEF0F4")) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                        setMargins(dp(12), 0, dp(12), 0)
                    }
                )
            }
        }
        statValues = out
    }

    private fun pendingSegMs(now: Long): Long {
        if (!CamState.recording) return 0L
        val st = CamService.instance?.engine?.segmentStartMs ?: 0L
        return if (st > 0) (now - st).coerceAtLeast(0) else 0L
    }

    /** 本地待上传文件数：视频 mp4 与纯音频 m4a 分开数 */
    private fun localCounts(): Pair<Int, Int> {
        val base = getExternalFilesDir(null) ?: filesDir
        val vdir = CamService.instance?.videoDir ?: File(base, "videos")
        val adir = CamService.instance?.audioDir ?: File(base, "audio")
        val v = try {
            vdir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") && !f.name.startsWith(".") }?.size ?: 0
        } catch (_: Exception) {
            0
        }
        val a = try {
            adir.listFiles { f -> f.isFile && f.name.endsWith(".m4a") && !f.name.startsWith(".") }?.size ?: 0
        } catch (_: Exception) {
            0
        }
        return Pair(v, a)
    }

    private fun statsItems(): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        val out = ArrayList<Pair<String, String>>(8)
        if (CamState.recording && CamState.sessionStartMs > 0) {
            val sessionSec = ((now - CamState.sessionStartMs) / 1000).coerceAtLeast(0)
            val cam = when {
                CamState.cameraLabel.startsWith("仅") -> "仅音频"
                CamState.cameraLabel.startsWith("前") -> "前置"
                else -> "后置"
            }
            out.add("本次已录制" to "${HomeHttpServer.fmtDuration(sessionSec)}（$cam）")
        } else {
            out.add("本次已录制" to "未录制")
        }
        val pMs = pendingSegMs(now)
        val totalSec = (Prefs.statRecordMs(this) + pMs) / 1000
        out.add("累计已录制" to HomeHttpServer.fmtDuration(totalSec))
        out.add("已录视频" to "${Prefs.statVideoSegments(this)} 段")
        out.add("已录音频" to "${Prefs.statAudioSegments(this)} 段")
        val (lv, la) = localCounts()
        out.add("本地待上传" to "视频 $lv · 音频 $la")
        out.add("正在上传中" to "${CamState.uploadingCount} 个")
        out.add("上传速度" to fmtRate(CamState.uploadBps))
        out.add(
            "上传成功" to "视频 ${Prefs.statUploadedVideo(this)} · 音频 ${Prefs.statUploadedAudio(this)}"
        )
        return out
    }

    private fun fmtRate(bps: Long): String {
        return when {
            bps >= 1024L * 1024L -> String.format(Locale.US, "%.2fMB/s", bps / 1024.0 / 1024.0)
            bps >= 1024L -> "${bps / 1024}KB/s"
            bps > 0L -> "${bps}B/s"
            else -> "0KB/s"
        }
    }

    private fun refreshPage() {
        val nowWall = System.currentTimeMillis()
        if (nowWall - lastDevicesPollAt > 10000) refreshDevices(false)
        if (nowWall - lastBatteryPollAt > 10000) {
            lastBatteryPollAt = nowWall
            pollBatteries()
        }
        val active = recordingActive()
        val statusText = if (active) "● 录制中" else "○ 未录制"
        if (txtStatus.text.toString() != statusText) {
            txtStatus.text = statusText
            txtStatus.setTextColor(Color.parseColor(if (active) "#0FA958" else "#9AA0A6"))
        }
        val items = statsItems()
        for (i in statValues.indices) {
            if (i < items.size) {
                val v = items[i].second
                if (statValues[i].text.toString() != v) statValues[i].text = v
            }
        }
        if (CamState.lastError.isEmpty()) {
            if (errView.visibility != View.GONE) errView.visibility = View.GONE
        } else {
            val errText = "错误：${CamState.lastError}"
            if (errView.visibility != View.VISIBLE) errView.visibility = View.VISIBLE
            if (errView.text.toString() != errText) errView.text = errText
        }
        updatePcBar()
        updateRecordButtons()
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

    // ---------- 录制控制 ----------

    private fun recordingActive(): Boolean = CamState.recording || CamService.instance?.engine != null

    private fun updateRecordButtons() {
        val active = recordingActive()
        val activeAudio = active && CamState.audioOnly
        val activeVideo = active && !CamState.audioOnly
        val state = (if (activeVideo) 1 else 0) or (if (activeAudio) 2 else 0)
        if (state == lastBtnState) return
        lastBtnState = state
        btnSwitch.isEnabled = !activeAudio
        btnSwitch.alpha = if (activeAudio) 0.4f else 1f
        btnVideo.text = if (activeVideo) "停止视频录制" else "开始视频录制"
        btnVideo.setBackgroundResource(if (activeVideo) R.drawable.bg_btn_red else R.drawable.bg_btn_green)
        btnAudio.text = if (activeAudio) "停止音频录制" else "开始音频录制"
        btnAudio.setBackgroundResource(if (activeAudio) R.drawable.bg_btn_red else R.drawable.bg_btn_green)
    }

    private fun onVideoButton() {
        if (recordingActive()) {
            if (CamState.audioOnly) switchRecordingModeUi(false) else stopRecordingFromUi()
        } else {
            startRecordingFromUi(false)
        }
        updateRecordButtons()
    }

    private fun onAudioButton() {
        if (recordingActive()) {
            if (!CamState.audioOnly) switchRecordingModeUi(true) else stopRecordingFromUi()
        } else {
            startRecordingFromUi(true)
        }
        updateRecordButtons()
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
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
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
        updateRecordButtons()
    }

    // ---------- 手机列表 ----------

    private fun parseCachedDevices(): List<Devices.Dev> {
        val cache = Prefs.devicesCache(this)
        val list = if (cache.isEmpty()) emptyList() else Devices.parse(cache, Prefs.deviceId(this))
        return Devices.withSelf(this, list)
    }

    /** 从电脑端 /devices 同步手机列表（约每 10 秒一次；点刷新强制） */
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
                    Prefs.setDevicesCache(this, raw)
                    devices = Devices.withSelf(this, Devices.parse(raw, Prefs.deviceId(this)))
                    if (!Prefs.statsCloudBackfilled(this)) backfillCloudStatsIfNeeded()
                } else {
                    devicesOnline = false
                    if (devices.isEmpty()) devices = parseCachedDevices()
                }
                updateDeviceHeader()
                // 手机列表内容没变化时不重建卡片：避免电量等状态被重置后重新拉取而反复闪烁
                if (devicesSig() != lastDevicesSig) renderDevices()
                // 电量按需重新拉取，仅在有新值时更新文字（旧值保留显示）
                lastBatteryPollAt = 0L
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
            pc.isEmpty() -> "请先填写电脑的 Tailscale 地址；多台手机填同一地址后会自动出现在这里"
            devicesOnline == false -> "电脑端连不上，显示上次同步的列表（离线设备只能看云端缓存）"
            devicesOnline == true -> "共 ${devices.size} 台手机 · 其他手机填写同一电脑地址即可加入"
            else -> "正在同步电脑端设备列表…"
        }
        if (txtDevMsg.text.toString() != msg) txtDevMsg.text = msg
    }

    private fun renderDevices() {
        updateDeviceHeader()
        lastDevicesSig = devicesSig()
        devicesContainer.removeAllViews()
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val dark = Color.parseColor("#1A1C1E")
        val gray = Color.parseColor("#8A8F98")
        val pc = Prefs.pcUrl(this)
        dlgBatteryViews.clear()
        for (dev in devices) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_page_card)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            // 第一行：设备名称 + 本机标记 + 在线状态 + IP
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            head.addView(
                TextView(this).apply {
                    text = dev.name
                    textSize = 14.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(dark)
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (dev.isSelf) {
                head.addView(TextView(this).apply {
                    text = " 本机"
                    textSize = 10.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0FA958"))
                })
            }
            head.addView(TextView(this).apply {
                text = if (dev.online) "● " else "○ "
                textSize = 10.5f
                setTextColor(if (dev.online) Color.parseColor("#0FA958") else gray)
                setPadding(dp(8), 0, dp(2), 0)
            })
            head.addView(TextView(this).apply {
                text = dev.ip.ifEmpty { "未上报地址" }
                textSize = 10.5f
                setTextColor(gray)
            })
            card.addView(head)
            // 第二行：电量/充电功率 + 云端视频/音频数量
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            val cachedBat = batteryCache[dev.folder]
            val batTv = TextView(this).apply {
                if (dev.camUrl == null) {
                    text = "无地址"
                    setTextColor(batteryColor(null))
                } else if (cachedBat != null) {
                    text = cachedBat.first
                    setTextColor(cachedBat.second)
                } else {
                    text = batteryText(null)
                    setTextColor(batteryColor(null))
                }
                textSize = 10.5f
            }
            dlgBatteryViews[dev.folder] = batTv
            info.addView(batTv)
            info.addView(
                TextView(this).apply {
                    text = "  ·  视频 ${dev.videoCount} · 音频 ${dev.audioCount} · 文件夹 ${dev.folder}"
                    textSize = 10f
                    setTextColor(gray)
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            card.addView(info)

            val cam = dev.camUrl
            fun addRow(top: Int, left: Pair<String, () -> Unit>, right: Pair<String, () -> Unit>) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val b1 = makeButton(left.first, R.drawable.bg_btn_light, dark, 13f) { left.second() }
                val b2 = makeButton(right.first, R.drawable.bg_btn_light, dark, 13f) { right.second() }
                row.addView(b1, LinearLayout.LayoutParams(0, dp(36), 1f))
                row.addView(b2, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(8) })
                card.addView(
                    row,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(top)
                    }
                )
            }
            fun needAddr(action: () -> Unit) {
                if (cam == null) {
                    Toast.makeText(this, "该设备未上报地址（只能用云端缓存）", Toast.LENGTH_SHORT).show()
                } else {
                    action()
                }
            }
            addRow(8, "实时画面" to {
                needAddr {
                    startActivity(
                        Intent(this, LiveActivity::class.java)
                            .putExtra("base", cam)
                            .putExtra("title", dev.name)
                    )
                }
            }, "实时音频" to {
                needAddr {
                    startActivity(
                        Intent(this, AudioActivity::class.java)
                            .putExtra("base", cam)
                            .putExtra("title", dev.name)
                    )
                }
            })
            addRow(6, "本地缓存" to {
                needAddr {
                    startActivity(
                        Intent(this, FilesActivity::class.java)
                            .putExtra("base", cam)
                            .putExtra("title", "${dev.name} · 本地缓存")
                    )
                }
            }, "云端缓存" to {
                if (pc.isEmpty()) {
                    Toast.makeText(this, "请先设置电脑端地址", Toast.LENGTH_SHORT).show()
                    showSettingsDialog()
                } else {
                    startActivity(
                        Intent(this, FilesActivity::class.java)
                            .putExtra("base", pc)
                            .putExtra("device", dev.folder)
                            .putExtra("title", "${dev.name} · 云端缓存")
                    )
                }
            })
            devicesContainer.addView(
                card,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            )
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

    private fun pollBatteries() {
        for (dev in devices) {
            val cam = dev.camUrl ?: continue
            val key = dev.folder
            var start = false
            synchronized(batteryLock) {
                if (!batteryFetching.contains(key)) {
                    batteryFetching.add(key)
                    start = true
                }
            }
            if (!start) continue
            // 每轮获取电量都先显示「电量 获取中…」，让获取过程可见
            val loadingText = batteryText(null)
            val loadingColor = batteryColor(null)
            batteryCache[key] = Pair(loadingText, loadingColor)
            val loadingTv = dlgBatteryViews[key]
            if (loadingTv != null && loadingTv.text.toString() != loadingText) {
                loadingTv.text = loadingText
                loadingTv.setTextColor(loadingColor)
            }
            Thread({
                val startedAt = System.currentTimeMillis()
                var pct = -1
                var charging = false
                var full = false
                var watts = -1.0
                try {
                    val c = URL(cam + "/status").openConnection() as HttpURLConnection
                    c.connectTimeout = 6000
                    c.readTimeout = 6000
                    if (c.responseCode == 200) {
                        val body = c.inputStream.bufferedReader().use { it.readText() }
                        val j = JSONObject(body)
                        pct = j.optInt("battery", -1)
                        charging = j.optBoolean("charging", false)
                        full = j.optBoolean("chargingFull", false)
                        watts = j.optDouble("chargeW", -1.0)
                        if (watts.isNaN()) watts = -1.0
                    }
                    try {
                        c.disconnect()
                    } catch (_: Exception) {
                    }
                } catch (_: Exception) {
                }
                // 本机网络很快时也让「获取中」至少显示 500ms，确保能看到获取过程
                val remain = 500L - (System.currentTimeMillis() - startedAt)
                if (remain > 0) {
                    try {
                        Thread.sleep(remain)
                    } catch (_: InterruptedException) {
                    }
                }
                synchronized(batteryLock) { batteryFetching.remove(key) }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    val text: String
                    val color: Int
                    if (pct >= 0) {
                        text = batteryDetailText(pct, charging, full, watts)
                        color = batteryColor(pct)
                    } else {
                        text = batteryText(-1)
                        color = batteryColor(-1)
                    }
                    batteryCache[key] = Pair(text, color)
                    val tv = dlgBatteryViews[key] ?: return@runOnUiThread
                    if (tv.text.toString() != text) tv.text = text
                    tv.setTextColor(color)
                }
            }, "hc-batt-$key").start()
        }
    }

    private fun fetchCloudCount(folder: String, type: String): Long {
        return try {
            val base = Prefs.pcUrl(this)
            if (base.isEmpty()) return -1L
            val url = URL(
                base.trimEnd('/') + "/files?device=" + URLEncoder.encode(folder, "UTF-8") +
                        "&type=" + type + "&limit=1"
            )
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 6000
            val code = c.responseCode
            val n = c.getHeaderField("X-Total-Count")?.toLongOrNull() ?: -1L
            try {
                c.disconnect()
            } catch (_: Exception) {
            }
            if (code == 200 && n >= 0) n else -1L
        } catch (_: Exception) {
            -1L
        }
    }

    /** 首次配置电脑端后一次性从云端回填视频+音频数量（取电脑端 video/audio 列表的 X-Total-Count） */
    private fun backfillCloudStatsIfNeeded() {
        if (Prefs.statsCloudBackfilled(this)) return
        if (Prefs.pcUrl(this).isEmpty()) return
        Thread({
            try {
                val folder = Prefs.uploadFolder(this)
                val cloudV = fetchCloudCount(folder, "video")
                val cloudA = fetchCloudCount(folder, "audio")
                if (cloudV >= 0 && cloudA >= 0) {
                    val (lv, la) = localCounts()
                    Prefs.backfillStatsFromCloud(this, cloudV, cloudA, lv.toLong(), la.toLong())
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
        tv.isClickable = true
        tv.isFocusable = true
        tv.setPadding((8 * d).toInt(), 0, (8 * d).toInt(), 0)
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
                try {
                    val c = URL(url.trimEnd('/') + "/ping").openConnection() as HttpURLConnection
                    c.connectTimeout = 4000
                    c.readTimeout = 4000
                    val code = c.responseCode
                    val body = c.inputStream.bufferedReader().use { it.readText() }
                    try {
                        c.disconnect()
                    } catch (_: Exception) {
                    }
                    ok = code == 200 && body.trim().equals("pong", ignoreCase = true)
                    msg = if (ok) "连接成功 ✓ 电脑端在线" else "连接失败：HTTP $code"
                } catch (e: Exception) {
                    msg = "连接失败：${e.message ?: e.javaClass.simpleName}"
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
                batteryCache.clear()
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
