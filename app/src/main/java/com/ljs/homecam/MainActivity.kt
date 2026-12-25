package com.ljs.homecam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import com.ljs.homecam.cam.RecorderEngine
import com.ljs.homecam.net.HomeHttpServer
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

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
    private lateinit var imgFloatBg: ImageView
    private lateinit var floatGlassOverlay: View
    private var captureBmp: Bitmap? = null
    private var blurRunning = false
    private var blurBusy = false
    private var blurGen = 0
    private val blurHandler = Handler(Looper.getMainLooper())
    private var lastFloatState = -1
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
        imgFloatBg = findViewById(R.id.imgFloatBg)
        floatGlassOverlay = findViewById(R.id.floatGlassOverlay)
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

    /** 圆形悬浮按钮：默认可停靠右边、上下居中；可拖拽；轻点（未拖动）进入控制页面 */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatBar() {
        val density = resources.displayMetrics.density
        rootContainer.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (floatBar.width > 0 && rootContainer.width > 0 && rootContainer.height > 0) {
                    // 默认靠右边、上下居中（留 4dp 边距不贴死屏幕边缘）
                    floatBar.x = rootContainer.width - floatBar.width - 4 * density
                    floatBar.y = (rootContainer.height - floatBar.height) / 2f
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
                        if (!moved) startActivity(Intent(this@MainActivity, ControlActivity::class.java))
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> return true
                }
                return false
            }
        })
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

    private fun stopRecordingFromUi() {
        Prefs.setRecordingDesired(this, false)
        val svc = CamService.instance
        if (svc != null) svc.stopRecordingAndKeepUpload() else CamService.stop(this)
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
        // 主界面可见时才开始真背景模糊（后台/锁屏不跑）
        blurRunning = true
        blurHandler.removeCallbacks(blurTick)
        blurHandler.postDelayed(blurTick, 120)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
        // 切后台/锁屏立即停止模糊，不耗电
        blurRunning = false
        blurHandler.removeCallbacks(blurTick)
        blurGen++
        imgFloatBg.setImageDrawable(null)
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

    private fun setFloatText(tv: TextView, s: String) {
        if (tv.text.toString() != s) tv.text = s
    }

    private fun refreshUi() {
        attachPreview()
        val now = System.currentTimeMillis()
        val active = CamState.recording || CamService.instance?.engine != null
        // 状态行
        if (CamState.recording && CamState.sessionStartMs > 0) {
            val sessionSec = ((now - CamState.sessionStartMs) / 1000).coerceAtLeast(0)
            val dur = HomeHttpServer.fmtDuration(sessionSec)
            val text = if (CamState.audioOnly) "● $dur 音" else "● $dur"
            setFloatText(txtStatus, text)
            txtStatus.setTextColor(Color.parseColor("#FF067A43"))
        } else {
            setFloatText(txtStatus, "○ 未录制")
            txtStatus.setTextColor(Color.parseColor("#FF1F2937"))
        }
        // 累计录制 / 本地待传 / 正在上传 / 上传速度 / 上传成功
        val pMs = pendingSegMs(now)
        val totalSec = (Prefs.statRecordMs(this) + pMs) / 1000
        setFloatText(txtTotal, "累计录制 ${HomeHttpServer.fmtDuration(totalSec)}")
        val (lv, la) = localCounts()
        setFloatText(txtLocal, "本地待传 ${lv + la} 段")
        setFloatText(txtUploading, "正在上传 ${CamState.uploadingCount} 段")
        setFloatText(txtRate, "上传速度 ${fmtRate(CamState.uploadBps)}")
        setFloatText(txtUploaded, "上传成功 ${Prefs.statUploadedVideo(this) + Prefs.statUploadedAudio(this)} 段")
        // 玻璃罩层底色：未录制烟色玻璃，录制中绿色玻璃
        val state = if (active) 1 else 0
        if (state != lastFloatState || floatGlassOverlay.tag != state) {
            lastFloatState = state
            floatGlassOverlay.tag = state
            floatGlassOverlay.setBackgroundResource(if (active) R.drawable.bg_float_glass_rec else R.drawable.bg_float_glass)
            floatBar.contentDescription = if (active) "记录仪：录制中，点击打开控制页面" else "记录仪：未录制，点击打开控制页面"
        }
    }

    // ---------- 悬浮球真背景模糊（仅主界面可见且有预览画面时运行） ----------

    private val blurTick = object : Runnable {
        override fun run() {
            if (!blurRunning) return
            requestBlurFrame()
            blurHandler.postDelayed(this, 150)
        }
    }

    private fun clearFloatBlur() {
        if (imgFloatBg.drawable != null) imgFloatBg.setImageDrawable(null)
    }

    private fun requestBlurFrame() {
        if (blurBusy) return
        // 没有预览画面（未录制/仅音频/预览未附着）时清掉模糊底图，只显示半透明玻璃罩层
        if (attachedEngine == null) {
            clearFloatBlur()
            return
        }
        val sv = preview
        if (!sv.holder.surface.isValid || sv.width <= 0 || sv.height <= 0) return
        val size = floatBar.width
        if (size <= 0) return
        val left = floatBar.x.roundToInt().coerceIn(0, (sv.width - size).coerceAtLeast(0))
        val top = floatBar.y.roundToInt().coerceIn(0, (sv.height - size).coerceAtLeast(0))
        val existing = captureBmp
        val bmp: Bitmap = if (existing != null && existing.width == size && existing.height == size) {
            existing
        } else {
            val nb = try {
                Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            } catch (_: Exception) {
                return
            }
            captureBmp = nb
            nb
        }
        val gen = blurGen
        blurBusy = true
        try {
            PixelCopy.request(sv, Rect(left, top, left + size, top + size), bmp, { result ->
                blurBusy = false
                if (!blurRunning || result != PixelCopy.SUCCESS || gen != blurGen) return@request
                val small = blurFromCapture(bmp) ?: return@request
                val d = RoundedBitmapDrawableFactory.create(resources, small)
                d.isCircular = true
                imgFloatBg.setImageDrawable(d)
            }, blurHandler)
        } catch (_: Exception) {
            // 个别机型不支持 PixelCopy：退回半透明玻璃罩层效果
            blurBusy = false
        }
    }

    /** 把抓到的悬浮球区域缩到 64×64 并做两遍盒式模糊 */
    private fun blurFromCapture(src: Bitmap): Bitmap? {
        return try {
            val n = 64
            val small = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(small)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(src, Rect(0, 0, src.width, src.height), Rect(0, 0, n, n), paint)
            val pix = IntArray(n * n)
            small.getPixels(pix, 0, n, 0, 0, n, n)
            boxBlur(pix, n, n, 6, 2)
            small.setPixels(pix, 0, n, 0, 0, n, n)
            small
        } catch (_: Exception) {
            null
        }
    }

    private fun boxBlur(pix: IntArray, w: Int, h: Int, radius: Int, passes: Int) {
        val tmp = IntArray(pix.size)
        val count = radius * 2 + 1
        repeat(passes) {
            // 横向
            for (y in 0 until h) {
                val base = y * w
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                for (i in -radius..radius) {
                    val p = pix[base + i.coerceIn(0, w - 1)]
                    a += (p ushr 24) and 0xFF
                    r += (p ushr 16) and 0xFF
                    g += (p ushr 8) and 0xFF
                    b += p and 0xFF
                }
                for (x in 0 until w) {
                    tmp[base + x] = ((a / count) shl 24) or ((r / count) shl 16) or ((g / count) shl 8) or (b / count)
                    val po = pix[base + (x - radius).coerceIn(0, w - 1)]
                    val pin = pix[base + (x + radius + 1).coerceIn(0, w - 1)]
                    a += ((pin ushr 24) and 0xFF) - ((po ushr 24) and 0xFF)
                    r += ((pin ushr 16) and 0xFF) - ((po ushr 16) and 0xFF)
                    g += ((pin ushr 8) and 0xFF) - ((po ushr 8) and 0xFF)
                    b += (pin and 0xFF) - (po and 0xFF)
                }
            }
            // 纵向：tmp -> pix
            for (x in 0 until w) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                for (i in -radius..radius) {
                    val p = tmp[i.coerceIn(0, h - 1) * w + x]
                    a += (p ushr 24) and 0xFF
                    r += (p ushr 16) and 0xFF
                    g += (p ushr 8) and 0xFF
                    b += p and 0xFF
                }
                for (y in 0 until h) {
                    pix[y * w + x] = ((a / count) shl 24) or ((r / count) shl 16) or ((g / count) shl 8) or (b / count)
                    val po = tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                    val pin = tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                    a += ((pin ushr 24) and 0xFF) - ((po ushr 24) and 0xFF)
                    r += ((pin ushr 16) and 0xFF) - ((po ushr 16) and 0xFF)
                    g += ((pin ushr 8) and 0xFF) - ((po ushr 8) and 0xFF)
                    b += (pin and 0xFF) - (po and 0xFF)
                }
            }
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
}
