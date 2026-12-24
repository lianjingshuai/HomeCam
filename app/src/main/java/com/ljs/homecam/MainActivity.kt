package com.ljs.homecam

import android.Manifest
import android.annotation.SuppressLint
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
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.ljs.homecam.cam.RecorderEngine
import com.ljs.homecam.net.HomeHttpServer
import com.ljs.homecam.net.StorageCleanup
import com.ljs.homecam.viewer.AudioActivity
import com.ljs.homecam.viewer.FilesActivity
import com.ljs.homecam.viewer.LiveActivity
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

class MainActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var preview: SurfaceView
    private lateinit var rootContainer: FrameLayout
    private lateinit var floatBar: View
    private lateinit var txtStatus: TextView
    private lateinit var txtTotal: TextView
    private lateinit var txtLocal: TextView
    private lateinit var txtUploading: TextView
    private lateinit var txtRate: TextView
    private lateinit var txtUploaded: TextView
    private var controlDialog: Dialog? = null
    private var dlgStatValues: List<TextView> = emptyList()
    private var dlgErrorView: TextView? = null
    private var dlgBtnSwitch: TextView? = null
    private var dlgBtnVideo: TextView? = null
    private var dlgBtnAudio: TextView? = null
    private var dlgStatusView: TextView? = null
    private var dlgPcView: TextView? = null
    private var dlgDevicesContainer: LinearLayout? = null
    private var dlgDevicesMsg: TextView? = null
    private val dlgBatteryViews = LinkedHashMap<String, TextView>()
    private val batteryFetching = HashSet<String>()
    private val batteryLock = Any()
    private var lastBatteryPollAt = 0L
    private var devices: List<Devices.Dev> = emptyList()
    private var devicesLoading = false
    private var lastDevicesPollAt = 0L
    private var devicesOnline: Boolean? = null
    private val ui = Handler(Looper.getMainLooper())
    private var attachedEngine: RecorderEngine? = null

    private val tick = object : Runnable {
        override fun run() {
            refreshUi()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        preview = findViewById(R.id.preview)
        rootContainer = findViewById(R.id.rootContainer)
        floatBar = findViewById(R.id.floatBar)
        txtStatus = findViewById(R.id.txtStatus)
        txtTotal = findViewById(R.id.txtTotal)
        txtLocal = findViewById(R.id.txtLocal)
        txtUploading = findViewById(R.id.txtUploading)
        txtRate = findViewById(R.id.txtRate)
        txtUploaded = findViewById(R.id.txtUploaded)
        preview.holder.addCallback(this)
        setupFloatBar()
        handleIntentConfig(intent)
        // 默认不占摄像头：只有之前点过「开始录制」（或刚点开始）才自动拉起
        if (Prefs.recordMode(this) == "audio") ensurePermsAndStartAudio() else ensurePermsAndStart()
        ensureStandbyService()
        backfillCloudStatsIfNeeded()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentConfig(intent)
    }

    /** 调试入口：am start --es set_min_free_mb 500 / --es set_local_record 0|1 */
    private fun handleIntentConfig(i: Intent?) {
        if (i == null) return
        var changed = false
        i.getStringExtra("set_min_free_mb")?.toLongOrNull()?.let {
            getSharedPreferences("homecam", MODE_PRIVATE).edit().putLong("min_free_mb", it).apply()
            changed = true
        }
        i.getStringExtra("set_local_record")?.let {
            Prefs.setRecordingDesired(this, it == "1" || it == "true")
            changed = true
        }
        if (changed) CamService.instance?.kickUpload()
    }

    /** 悬浮小窗：可拖拽；轻点（未拖动）打开功能弹窗 */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatBar() {
        val density = resources.displayMetrics.density
        rootContainer.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (floatBar.width > 0 && rootContainer.height > 0) {
                    floatBar.x = 10 * density
                    floatBar.y = rootContainer.height - floatBar.height - 18 * density
                    rootContainer.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
            }
        })
        floatBar.setOnTouchListener(object : View.OnTouchListener {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0f
            private var startY = 0f
            private var moved = false
            override fun onTouch(v: View, ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startX = v.x
                        startY = v.y
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY
                        if (!moved && Math.hypot(dx.toDouble(), dy.toDouble()) > 6 * density) moved = true
                        if (moved) {
                            val parent = v.parent as? View ?: return true
                            val maxX = (parent.width - v.width).coerceAtLeast(0).toFloat()
                            val maxY = (parent.height - v.height).coerceAtLeast(0).toFloat()
                            v.x = (startX + dx).coerceIn(0f, maxX)
                            v.y = (startY + dy).coerceIn(0f, maxY)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) showControlDialog()
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> return true
                }
                return false
            }
        })
    }

    private fun recordingActive(): Boolean = CamState.recording || CamService.instance?.engine != null

    private fun startRecordingFromUi(audioMode: Boolean) {
        Prefs.setRecordMode(this, if (audioMode) "audio" else "video")
        Prefs.setRecordingDesired(this, true)
        if (audioMode) ensurePermsAndStartAudio() else ensurePermsAndStart()
    }

    private fun stopRecordingFromUi() {
        // 停止录制并释放摄像头/麦克风；服务保留继续把本地没上传的片段传完，传完自动退出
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

    /** 权限就绪后：按当前期望模式启动或切换录制（服务不存在则启动；引擎模式不符则切换） */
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

    /** 点悬浮窗弹出的功能弹窗：统计卡片 / 切换摄像头与开始停止录制 / 手机查看入口 */
    private fun showControlDialog() {
        try {
            controlDialog?.dismiss()
        } catch (_: Exception) {
        }
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val dark = Color.parseColor("#1A1C1E")
        val gray = Color.parseColor("#8A8F98")

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundResource(R.drawable.bg_dialog)
            clipToOutline = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
        }
        scroll.addView(
            root,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )

        // 标题 + 录制状态（绿点）
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            TextView(this).apply {
                text = "记录仪"
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(dark)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        val statusTv = TextView(this).apply {
            text = "○ 未录制"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(gray)
        }
        titleRow.addView(TextView(this).apply {
            text = "设置"
            textSize = 11f
            setTextColor(Color.parseColor("#1E88E5"))
            setPadding(dp(4), 0, dp(10), 0)
            isClickable = true
            setOnClickListener { showSettingsDialog() }
        })
        val verName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        titleRow.addView(TextView(this).apply {
            text = "v$verName"
            textSize = 10f
            setTextColor(gray)
            setPadding(0, 0, dp(8), 0)
        })
        titleRow.addView(statusTv)
        dlgStatusView = statusTv
        root.addView(titleRow)

        // 统计卡片：2 列 × 3 行
        val statItems = statsItems()
        val statsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val statValues = ArrayList<TextView>()
        val rowCount = (statItems.size + 1) / 2
        for (r in 0 until rowCount) {
            val rowL = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val idx = r * 2 + c
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(7), dp(4), dp(7), dp(4))
                }
                if (idx < statItems.size) {
                    cell.addView(TextView(this).apply {
                        text = statItems[idx].first
                        textSize = 10f
                        setTextColor(gray)
                    })
                    val valueTv = TextView(this).apply {
                        text = statItems[idx].second
                        textSize = 12f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(dark)
                        setPadding(0, dp(1), 0, 0)
                    }
                    statValues.add(valueTv)
                    cell.addView(valueTv)
                }
                rowL.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            statsCard.addView(
                rowL,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        dlgStatValues = statValues
        root.addView(
            statsCard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        )
        val errView = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#E5484D"))
            setPadding(dp(4), dp(4), dp(4), 0)
            visibility = View.GONE
        }
        dlgErrorView = errView
        root.addView(errView)

        // 电脑端地址栏（点按打开设置）
        val pcTv = TextView(this).apply {
            text = "电脑端：未配置（点此填写电脑地址）"
            textSize = 10.5f
            setTextColor(gray)
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isClickable = true
            setOnClickListener { showSettingsDialog() }
        }
        dlgPcView = pcTv
        root.addView(
            pcTv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        )

        // 录制操作：第一行 切换摄像头 + 视频录制；第二行 仅音频录制（不开相机，省电省空间）
        val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnSwitch = makeDialogButton("切换前后摄像头", R.drawable.bg_btn_light, dark) {
            CamService.instance?.switchCamera()
        }
        val btnVideo = makeDialogButton("开始视频录制", R.drawable.bg_btn_green, Color.WHITE) {
            if (recordingActive()) {
                if (CamState.audioOnly) switchRecordingModeUi(false) else stopRecordingFromUi()
            } else {
                startRecordingFromUi(false)
            }
            updateDialogButtons()
        }
        val btnAudio = makeDialogButton("开始音频录制", R.drawable.bg_btn_green, Color.WHITE) {
            if (recordingActive()) {
                if (!CamState.audioOnly) switchRecordingModeUi(true) else stopRecordingFromUi()
            } else {
                startRecordingFromUi(true)
            }
            updateDialogButtons()
        }
        dlgBtnSwitch = btnSwitch
        dlgBtnVideo = btnVideo
        dlgBtnAudio = btnAudio
        actRow.addView(btnSwitch, LinearLayout.LayoutParams(0, dp(38), 1f))
        actRow.addView(
            btnVideo,
            LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(6) }
        )
        root.addView(
            actRow,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )
        root.addView(
            btnAudio,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(38)).apply { topMargin = dp(6) }
        )

        // 手机列表（来自电脑端 /devices 动态同步，多手机共享）
        dlgBatteryViews.clear()
        lastBatteryPollAt = 0L
        lastDevicesPollAt = 0L
        devicesOnline = null
        val devHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        devHeader.addView(
            TextView(this).apply {
                text = "手机列表（多手机）"
                textSize = 12.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(dark)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        devHeader.addView(
            makeDialogButton("刷新", R.drawable.bg_btn_light, dark, 11f) { refreshDevices(true) },
            LinearLayout.LayoutParams(dp(52), dp(26))
        )
        root.addView(
            devHeader,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )
        val devMsg = TextView(this).apply {
            text = "正在同步电脑端设备列表…"
            textSize = 10f
            setTextColor(gray)
            setPadding(dp(2), dp(2), dp(2), 0)
        }
        dlgDevicesMsg = devMsg
        root.addView(devMsg, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val devContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        dlgDevicesContainer = devContainer
        root.addView(
            devContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val btnClose = makeDialogButton("关闭", R.drawable.bg_btn_gray, Color.parseColor("#3C4043")) {
            controlDialog?.dismiss()
        }
        root.addView(
            btnClose,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34)).apply { topMargin = dp(6) }
        )

        val dlg = Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(scroll)
        dlg.setCanceledOnTouchOutside(true)
        dlg.setOnDismissListener {
            if (controlDialog === dlg) {
                controlDialog = null
                dlgStatValues = emptyList()
                dlgErrorView = null
                dlgBtnSwitch = null
                dlgBtnVideo = null
                dlgBtnAudio = null
                dlgStatusView = null
                dlgPcView = null
                dlgDevicesContainer = null
                dlgDevicesMsg = null
                dlgBatteryViews.clear()
                devicesLoading = false
                lastDevicesPollAt = 0L
            }
        }
        dlg.show()
        controlDialog = dlg
        val dm = resources.displayMetrics
        val w = (dm.widthPixels * 0.92f).toInt()
        val maxH = (dm.heightPixels * 0.88f).toInt()
        scroll.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
        )
        val h = if (scroll.measuredHeight > 0) scroll.measuredHeight.coerceAtMost(maxH) else maxH
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.setLayout(w, h)
        devices = parseCachedDevices()
        renderDevices()
        refreshDevices(true)
        refreshDialogStats()
    }

    private fun makeDialogButton(
        text: String,
        bgRes: Int,
        textColor: Int,
        textSize: Float = 12.5f,
        onClick: (TextView) -> Unit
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
        tv.setOnClickListener { onClick(tv) }
        return tv
    }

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
            renderDevices()
            return
        }
        devicesLoading = true
        dlgDevicesMsg?.text = "正在同步电脑端设备列表…"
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
                renderDevices()
                lastBatteryPollAt = 0L
            }
        }, "hc-dev-list").start()
    }

    /** 根据 devices 列表重建弹窗里的手机卡片（每台手机：实时画面/实时音频/本地缓存/云端缓存） */
    private fun renderDevices() {
        val container = dlgDevicesContainer ?: return
        container.removeAllViews()
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val dark = Color.parseColor("#1A1C1E")
        val gray = Color.parseColor("#8A8F98")
        val pc = Prefs.pcUrl(this)
        dlgPcView?.text = when {
            pc.isEmpty() -> "电脑端：未配置（点此填写电脑地址）"
            devicesOnline == true -> "电脑端：$pc · 已连接（点此修改）"
            devicesOnline == false -> "电脑端：$pc · 连不上（点此检查）"
            else -> "电脑端：$pc（点此修改）"
        }
        dlgDevicesMsg?.text = when {
            pc.isEmpty() -> "请点上方填写电脑的 Tailscale 地址；多台手机填同一地址后会自动出现在这里"
            devicesOnline == false -> "电脑端连不上，显示上次同步的列表（离线设备只能看云端缓存）"
            devicesOnline == true -> "共 ${devices.size} 台手机 · 其他手机填写同一电脑地址即可加入"
            else -> "正在同步电脑端设备列表…"
        }
        dlgBatteryViews.clear()
        for (dev in devices) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            head.addView(
                TextView(this).apply {
                    text = dev.name
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(dark)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
            if (dev.isSelf) {
                head.addView(TextView(this).apply {
                    text = " 本机"
                    textSize = 10f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.parseColor("#0FA958"))
                })
            }
            head.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            val batTv = TextView(this).apply {
                text = if (dev.camUrl == null) "未上报地址" else batteryText(null)
                textSize = 10f
                setTextColor(batteryColor(null))
                setPadding(0, 0, dp(8), 0)
            }
            dlgBatteryViews[dev.folder] = batTv
            head.addView(batTv)
            head.addView(TextView(this).apply {
                text = if (dev.online) "● " else "○ "
                textSize = 10f
                setTextColor(if (dev.online) Color.parseColor("#0FA958") else gray)
            })
            head.addView(TextView(this).apply {
                text = dev.ip.ifEmpty { dev.folder }
                textSize = 10f
                setTextColor(gray)
            })
            card.addView(head)
            val cam = dev.camUrl
            fun addRow(top: Int, left: Pair<String, () -> Unit>, right: Pair<String, () -> Unit>) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val b1 = makeDialogButton(left.first, R.drawable.bg_btn_light, dark, 12f) { left.second() }
                val b2 = makeDialogButton(right.first, R.drawable.bg_btn_light, dark, 12f) { right.second() }
                row.addView(b1, LinearLayout.LayoutParams(0, dp(32), 1f))
                row.addView(b2, LinearLayout.LayoutParams(0, dp(32), 1f).apply { marginStart = dp(6) })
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
            addRow(6, "实时画面" to {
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
            addRow(4, "本地缓存" to {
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
            container.addView(
                card,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
            )
        }
    }

    /** 设置弹窗：电脑端地址（Tailscale IP:端口）+ 本机设备名称，保存后立即注册并刷新手机列表 */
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
            setText(Prefs.pcUrl(this@MainActivity))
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
            setText(Prefs.deviceName(this@MainActivity))
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_btn_light)
        }
        root.addView(etName, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)))
        // 两个输入框互相隔离：当前焦点所在的输入框才接受修改；非焦点输入框内容被输入法/系统自动改动时立即还原
        fun guardField(et: EditText) {
            var last = et.text.toString()
            et.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val cur = s?.toString() ?: ""
                    if (cur == last) return
                    if (et.hasFocus()) {
                        last = cur
                    } else {
                        et.setText(last)
                        et.setSelection(last.length)
                    }
                }
            })
        }
        guardField(etPc)
        guardField(etName)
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
        val btnTest = makeDialogButton("测试连接", R.drawable.bg_btn_light, dark, 12.5f) {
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
        btnSave = makeDialogButton("保存并关闭", R.drawable.bg_btn_green, Color.WHITE, 12.5f) {
            val raw = etPc.text.toString().trim()
            val newUrl = Prefs.normalizePcUrl(raw)
            if (raw.isNotEmpty() && newUrl.isEmpty()) {
                tvTest.text = "电脑端地址格式不对，请填 IP 或 主机名[:端口]"
                tvTest.setTextColor(red)
                return@makeDialogButton
            }
            val oldUrl = Prefs.pcUrl(this)
            val oldName = Prefs.deviceName(this)
            val newName = etName.text.toString().trim()
                .ifEmpty { android.os.Build.MODEL?.trim().orEmpty().ifEmpty { "Android" } }
            if (newUrl != oldUrl) {
                Prefs.setServerFolder(this, "")
                Prefs.setDevicesCache(this, "")
            }
            if (newName != oldName) Prefs.setServerFolder(this, "")
            Prefs.setPcUrl(this, newUrl)
            Prefs.setDeviceName(this, newName)
            CamService.instance?.kickUpload()
            if (newUrl.isEmpty()) {
                Toast.makeText(this, "已保存（未填写电脑地址）", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
                if (controlDialog?.isShowing == true) {
                    devices = Devices.withSelf(this@MainActivity, emptyList())
                    devicesOnline = false
                    renderDevices()
                }
                return@makeDialogButton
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
                    if (controlDialog?.isShowing == true) refreshDevices(true)
                } else {
                    Toast.makeText(this, "已保存，但暂时连不上电脑端", Toast.LENGTH_SHORT).show()
                    if (controlDialog?.isShowing == true) refreshDevices(true)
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
        val btnCancel = makeDialogButton("关闭", R.drawable.bg_btn_gray, Color.parseColor("#3C4043"), 12f) {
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

    private fun ensurePermsAndStart() {
        if (!Prefs.recordingDesired(this)) return
        val miss = missingPerms()
        if (miss.isEmpty()) {
            startCamService()
        } else {
            requestPermissions(miss.toTypedArray(), 1001)
        }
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

    /** 仅音频录制只需要麦克风权限（不需要相机） */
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
            // 服务可能正处于「仅上传」模式：让它重新建引擎开始录
            svc.startRecordingAgain()
        } else {
            CamService.start(this)
        }
    }

    /** 没在录制但本地还有没上传的片段 → 起「仅上传」模式把它们传完 */
    /** 只要打开过 App：没在录制时也让服务以「待机」模式常驻（不占相机/麦克风），随时能查电量/充电功率/上传 */
    private fun ensureStandbyService() {
        if (Prefs.recordingDesired(this)) return
        if (CamService.instance != null) return
        CamService.startStandby(this)
    }

    /** 请求系统把本 App 加入电池优化白名单（锁屏/后台防杀，Redmi 6 的 MIUI 上尤其需要） */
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
    }

    override fun onResume() {
        super.onResume()
        ui.removeCallbacks(tick)
        ui.post(tick)
        // 回到前台时：只有处于「录制中」状态（点过开始录制）才保证服务在跑
        val audioMode = Prefs.recordMode(this) == "audio"
        val needOk = if (audioMode) {
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        } else {
            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        }
        if (Prefs.recordingDesired(this) && needOk) {
            onPermsReady()
        }
        ensureStandbyService()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        attachPreview()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        attachPreview()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val eng = attachedEngine
        attachedEngine = null
        try {
            eng?.setPreviewSurface(null)
        } catch (_: Exception) {
        }
    }

    private fun attachPreview() {
        val eng = CamService.instance?.engine ?: return
        if (!preview.holder.surface.isValid) return
        if (attachedEngine === eng) return
        attachedEngine = eng
        eng.setPreviewSurface(preview.holder.surface)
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

    /** 老版本升级或重装后一次性从云端回填视频+音频数量（取电脑端 video/audio 列表的 X-Total-Count）；连不上则下次启动再试 */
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
                    runOnUiThread { refreshUi() }
                }
            } catch (_: Exception) {
            }
        }, "hc-stats-backfill").start()
    }

    /** 弹窗里的录制统计（8 项，用于 2×4 对齐网格；视频/音频分开计数） */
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

    private fun refreshDialogStats() {
        if (controlDialog?.isShowing != true) return
        val nowWall = System.currentTimeMillis()
        if (nowWall - lastDevicesPollAt > 10000) refreshDevices(false)
        if (nowWall - lastBatteryPollAt > 10000) {
            lastBatteryPollAt = nowWall
            pollBatteries()
        }
        dlgStatusView?.let {
            if (recordingActive()) {
                it.text = "● 录制中"
                it.setTextColor(Color.parseColor("#0FA958"))
            } else {
                it.text = "○ 未录制"
                it.setTextColor(Color.parseColor("#9AA0A6"))
            }
        }
        val items = statsItems()
        for (i in dlgStatValues.indices) {
            if (i < items.size) dlgStatValues[i].text = items[i].second
        }
        val err = dlgErrorView
        if (err == null) {
            updateDialogButtons()
            return
        }
        if (CamState.lastError.isEmpty()) {
            err.visibility = View.GONE
        } else {
            err.visibility = View.VISIBLE
            err.text = "错误：${CamState.lastError}"
        }
        updateDialogButtons()
    }

    private fun batteryText(pct: Int?): String = when {
        pct == null -> "电量 …"
        pct < 0 -> "电量 --"
        else -> "电量 $pct%"
    }

    /** 充电中：电量 86% · 充电 6.8W；已充满：电量 100% · 已充满；未充电：只显示 电量 86% */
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

    /** 后台拉取各设备 /status 里的 battery 字段，更新弹窗设备卡片上的电量显示 */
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
            Thread({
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
                synchronized(batteryLock) { batteryFetching.remove(key) }
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    val tv = dlgBatteryViews[key] ?: return@runOnUiThread
                    if (pct >= 0) {
                        tv.text = batteryDetailText(pct, charging, full, watts)
                        tv.setTextColor(batteryColor(pct))
                    } else {
                        // 本次获取失败/超时：不保留旧值，直接显示 -- 让用户知道现在拿不到
                        tv.text = batteryText(-1)
                        tv.setTextColor(batteryColor(-1))
                    }
                }
            }, "hc-batt-$key").start()
        }
    }

    /** 同步弹窗里的录制按钮：当前模式显示「停止」，点另一模式按钮可直接切换 */
    private fun updateDialogButtons() {
        if (controlDialog?.isShowing != true) return
        val active = recordingActive()
        val activeAudio = active && CamState.audioOnly
        val activeVideo = active && !CamState.audioOnly
        dlgBtnSwitch?.let {
            it.isEnabled = !activeAudio
            it.alpha = if (activeAudio) 0.4f else 1f
        }
        dlgBtnVideo?.let {
            it.text = if (activeVideo) "停止视频录制" else "开始视频录制"
            it.setBackgroundResource(if (activeVideo) R.drawable.bg_btn_red else R.drawable.bg_btn_green)
            it.isEnabled = true
            it.alpha = 1f
        }
        dlgBtnAudio?.let {
            it.text = if (activeAudio) "停止音频录制" else "开始音频录制"
            it.setBackgroundResource(if (activeAudio) R.drawable.bg_btn_red else R.drawable.bg_btn_green)
            it.isEnabled = true
            it.alpha = 1f
        }
    }

    private fun refreshUi() {
        attachPreview()
        val now = System.currentTimeMillis()
        if (CamState.recording && CamState.sessionStartMs > 0) {
            val sessionSec = ((now - CamState.sessionStartMs) / 1000).coerceAtLeast(0)
            val dur = HomeHttpServer.fmtDuration(sessionSec)
            val text = if (CamState.audioOnly) "● $dur 音" else "● $dur"
            val ss = SpannableString(text)
            ss.setSpan(ForegroundColorSpan(Color.parseColor("#0FA958")), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            txtStatus.text = ss
        } else {
            txtStatus.text = "○ 未录制"
        }
        val pMs = pendingSegMs(now)
        val totalSec = (Prefs.statRecordMs(this) + pMs) / 1000
        txtTotal.text = "累计录制 ${HomeHttpServer.fmtDuration(totalSec)}"
        val (lv, la) = localCounts()
        txtLocal.text = "本地待传 ${lv + la} 段"
        txtUploading.text = "正在上传 ${CamState.uploadingCount} 段"
        txtRate.text = "上传速度 ${fmtRate(CamState.uploadBps)}"
        txtUploaded.text = "上传成功 ${Prefs.statUploadedVideo(this) + Prefs.statUploadedAudio(this)} 段"
        if (controlDialog?.isShowing == true) {
            refreshDialogStats()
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

    private fun fmtShort(b: Long): String {
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1fG", b / 1024.0 / 1024.0 / 1024.0)
            b >= 1024L * 1024L -> String.format(Locale.US, "%.0fM", b / 1024.0 / 1024.0)
            else -> "${b / 1024}K"
        }
    }

    private fun fmtBytes(b: Long): String {
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", b / 1024.0 / 1024.0 / 1024.0)
            b >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", b / 1024.0 / 1024.0)
            else -> "${b / 1024} KB"
        }
    }
}
