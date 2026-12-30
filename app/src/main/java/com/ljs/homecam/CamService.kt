package com.ljs.homecam

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ljs.homecam.cam.RecorderEngine
import com.ljs.homecam.net.HomeHttpServer
import com.ljs.homecam.net.StorageCleanup
import com.ljs.homecam.net.Uploader
import java.io.File

/**
 * 前台服务，两种模式：
 *  - 录制模式（ACTION_RECORD）：持有摄像头/麦克风持续录制 + 同时上传；
 *  - 仅上传模式（ACTION_UPLOAD_ONLY）：用户点了「停止录制」后释放摄像头，但服务继续把本地
 *    没上传的 mp4 全部传完，传完后自动退出；打开 App / 开机 / 保活检查发现本地还有没传的片段也会进入此模式。
 */
class CamService : Service() {
    companion object {
        private const val CHANNEL_ID = "homecam_fg"
        private const val NOTI_ID = 7101
        const val ACTION_RECORD = "com.ljs.homecam.action.RECORD"
        const val ACTION_UPLOAD_ONLY = "com.ljs.homecam.action.UPLOAD_ONLY"
        const val ACTION_STANDBY = "com.ljs.homecam.action.STANDBY"

        @Volatile var instance: CamService? = null

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(
                    ctx, Intent(ctx, CamService::class.java).setAction(ACTION_RECORD)
                )
            } catch (_: Exception) {
            }
        }

        fun startUploadOnly(ctx: Context) {
            try {
                ContextCompat.startForegroundService(
                    ctx, Intent(ctx, CamService::class.java).setAction(ACTION_UPLOAD_ONLY)
                )
            } catch (_: Exception) {
            }
        }

        /** 待机模式：不开相机/麦克风，只保留状态接口与上传，随时可查电量/充电功率 */
        fun startStandby(ctx: Context) {
            try {
                ContextCompat.startForegroundService(
                    ctx, Intent(ctx, CamService::class.java).setAction(ACTION_STANDBY)
                )
            } catch (_: Exception) {
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, CamService::class.java))
            } catch (_: Exception) {
            }
        }

        /** 本机本地还有没上传的文件（视频 mp4 / 纯音频 m4a）吗 */
        fun hasLocalPending(ctx: Context): Boolean {
            return try {
                val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
                for (sub in arrayOf("videos", "audio", "motion")) {
                    val dir = File(base, sub)
                    val n = dir.listFiles { f ->
                        f.isFile && !f.name.startsWith(".") && (f.name.endsWith(".mp4") || f.name.endsWith(".m4a"))
                    }?.size ?: 0
                    if (n > 0) return true
                }
                false
            } catch (_: Exception) {
                false
            }
        }
    }

    var videoDir: File? = null
        private set
    var audioDir: File? = null
        private set
    var motionDir: File? = null
        private set
    var engine: RecorderEngine? = null
        private set

    private var uploader: Uploader? = null
    private var server: HomeHttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var fgStarted = false
    private var fgType = 0
    @Volatile private var uploadOnly = false
    @Volatile private var audioOnlyMode = false
    @Volatile private var switching = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        val dir = File(getExternalFilesDir(null) ?: filesDir, "videos")
        dir.mkdirs()
        videoDir = dir
        val adir = File(getExternalFilesDir(null) ?: filesDir, "audio")
        adir.mkdirs()
        audioDir = adir
        val mdir = File(getExternalFilesDir(null) ?: filesDir, "motion")
        mdir.mkdirs()
        motionDir = mdir
        CamState.serviceRunning = true
        CamState.segmentsThisSession = 0
        CamState.pendingUploads = 0
        CamState.uploadingCount = 0
        CamState.uploadStatus = ""
        CamState.lastSavedName = ""
        acquireLocks()
        uploader = Uploader(applicationContext, { listOfNotNull(videoDir, audioDir, motionDir) }, { }, onIdle = { checkUploadOnlyDone() })
        server = HomeHttpServer(Prefs.port(applicationContext), { dir }, { adir }, { mdir }, { engine }, applicationContext)
        uploader?.start()
        server?.start()
        registerNetCallback()
        KeepAliveJobService.schedule(applicationContext)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        KeepAliveJobService.schedule(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when {
            action == ACTION_UPLOAD_ONLY || action == ACTION_STANDBY -> enterUploadOnly()
            action == ACTION_RECORD -> startRecordingOrResume()
            else -> {
                // START_STICKY 系统重启（intent==null）：按之前状态恢复
                if (Prefs.recordingDesired(applicationContext)) startRecordingOrResume() else enterUploadOnly()
            }
        }
        return START_STICKY
    }

    private fun ensureForeground(uploadOnlyMode: Boolean) {
        val types = if (Build.VERSION.SDK_INT >= 29) {
            when {
                uploadOnlyMode -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                audioOnlyMode -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        } else {
            0
        }
        if (fgStarted && fgType == types) return
        fgType = types
        fgStarted = true
        val pi = mainPendingIntent()
        val title = when {
            uploadOnlyMode -> "记录仪待机中"
            audioOnlyMode -> "记录仪运行中（仅音频）"
            else -> "记录仪运行中"
        }
        val text = when {
            uploadOnlyMode -> "未录制，可查看电量/上传（点按回到界面）"
            audioOnlyMode -> "仅音频录制并上传中（点按回到界面）"
            else -> "持续录制并上传中（点按回到界面）"
        }
        val noti = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ServiceCompat.startForeground(this, NOTI_ID, noti, types)
            } else {
                startForeground(NOTI_ID, noti)
            }
        } catch (e: Exception) {
            try {
                startForeground(NOTI_ID, noti)
            } catch (_: Exception) {
            }
        }
    }

    private fun mainPendingIntent(): PendingIntent {
        // 和桌面图标一致：只把已有任务栈拉到前台，保留当前页面；没有任务时才打开首页
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)
        val i = Intent(launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun updateNotification(title: String, text: String) {
        try {
            val pi = mainPendingIntent()
            val noti = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(pi)
                .build()
            NotificationManagerCompat.from(this).notify(NOTI_ID, noti)
        } catch (_: Exception) {
        }
    }

    private fun startRecordingOrResume() {
        if (switching) return
        uploadOnly = false
        acquireRecordWakeLock()
        val wantAudioOnly = Prefs.recordMode(applicationContext) == "audio"
        audioOnlyMode = engine?.isAudioOnly() ?: wantAudioOnly
        ensureForeground(false)
        if (engine == null) {
            val dir = videoDir ?: return
            val adir = audioDir ?: File(getExternalFilesDir(null) ?: filesDir, "audio").also {
                it.mkdirs()
                audioDir = it
            }
            val mdir = motionDir ?: File(getExternalFilesDir(null) ?: filesDir, "motion").also {
                it.mkdirs()
                motionDir = it
            }
            val eng = RecorderEngine(
                applicationContext, dir, adir,
                onSegmentSaved = { file, durMs -> onSegmentSaved(file, durMs) },
                onAudioSegmentSaved = { file, durMs, ao -> onAudioSegmentSaved(file, durMs, ao) },
                audioOnly = audioOnlyMode,
                motionDir = mdir,
                onMotionClipSaved = { file -> onMotionClipSaved(file) }
            )
            eng.listener = object : RecorderEngine.Listener {
                override fun onStateChanged() {
                    syncEngineState()
                }
            }
            engine = eng
            eng.start()
            eng.startRecording()
        } else {
            engine?.startRecording()
        }
        if (audioOnlyMode) {
            updateNotification("记录仪运行中（仅音频）", "仅音频录制并上传中（点按回到界面）")
        } else {
            updateNotification("记录仪运行中", "持续录制并上传中（点按回到界面）")
        }
        syncEngineState()
    }

    /** 停止录制并释放摄像头/麦克风；服务保留为「待机」模式（继续上传，且随时可查电量/状态），不自动退出 */
    private fun enterUploadOnly() {
        val eng = engine
        engine = null
        uploadOnly = true
        ensureForeground(true)
        CamState.recording = false
        CamState.audioOnly = false
        CamState.sessionStartMs = 0L
        CamState.cameraLabel = if (Prefs.cameraFront(applicationContext)) "前置摄像头" else "后置摄像头"
        CamState.lastError = ""
        if (eng != null) {
            Thread({
                // release 里会把当前正在录的片段收尾保存（触发 onSegmentSaved → kick）
                try {
                    eng.release()
                } catch (_: Exception) {
                }
                mainHandler.post {
                    // 等旧引擎片段收尾完再释放 CPU WakeLock（待机省电）
                    if (engine == null) releaseRecordWakeLock()
                    uploader?.kick()
                }
            }, "hc-stop-rec").start()
        } else {
            releaseRecordWakeLock()
        }
        updateNotification("记录仪待机中", "未录制，可查看电量/上传（点按回到界面）")
        uploader?.kick()
    }

    /** 用户点「停止录制」：停录+释放摄像头，服务留下继续上传，传完自动退出 */
    fun stopRecordingAndKeepUpload() {
        enterUploadOnly()
    }

    /** 仅上传模式下用户又点「开始录制」：重新建引擎开始录 */
    fun startRecordingAgain() {
        startRecordingOrResume()
    }

    /** 录制中直接切换模式（视频↔仅音频）：旧引擎先收尾保存当前片段并释放，再按新模式重新开录 */
    fun switchRecordingMode(audioMode: Boolean) {
        val old = engine ?: return
        if (old.isAudioOnly() == audioMode) return
        switching = true
        engine = null
        uploadOnly = false
        CamState.recording = false
        CamState.audioOnly = audioMode
        CamState.sessionStartMs = 0L
        CamState.cameraLabel = if (audioMode) "仅音频" else if (Prefs.cameraFront(applicationContext)) "前置摄像头" else "后置摄像头"
        CamState.lastError = ""
        Prefs.setRecordMode(applicationContext, if (audioMode) "audio" else "video")
        updateNotification("切换录制模式中…", "正在保存当前片段并切换到" + (if (audioMode) "仅音频录制" else "视频录制"))
        Thread({
            try {
                old.release()
            } catch (_: Exception) {
            }
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
            }
            mainHandler.post {
                switching = false
                if (!Prefs.recordingDesired(applicationContext)) {
                    enterUploadOnly()
                    return@post
                }
                audioOnlyMode = Prefs.recordMode(applicationContext) == "audio"
                startRecordingOrResume()
            }
        }, "hc-switch-mode").start()
    }

    private fun localPendingCount(): Int {
        var n = 0
        for (d in listOfNotNull(videoDir, audioDir, motionDir)) {
            n += try {
                d.listFiles { f ->
                    f.isFile && !f.name.startsWith(".") && (f.name.endsWith(".mp4") || f.name.endsWith(".m4a"))
                }?.size ?: 0
            } catch (_: Exception) {
                0
            }
        }
        return n
    }

    private fun checkUploadOnlyDone() {
        // 待机服务常驻：停止录制/上传完成后不再自动退出，保证随时能查电量与状态
    }

    private fun syncEngineState() {
        val e = engine ?: return
        CamState.recording = e.recording
        CamState.audioOnly = e.isAudioOnly()
        CamState.sessionStartMs = e.sessionStartMs
        CamState.cameraLabel = if (e.isAudioOnly()) "仅音频" else if (e.facingFront) "前置摄像头" else "后置摄像头"
        CamState.lastError = e.lastError
    }

    /** 视频 mp4 片段保存（视频模式）：视频计数 +1，录制时长按此段记一次 */
    private fun onSegmentSaved(file: File, durMs: Long) {
        CamState.segmentsThisSession++
        CamState.lastSavedName = file.name
        Prefs.addStatVideoSegment(applicationContext)
        Prefs.addStatRecordMs(applicationContext, durMs)
        val deleted = StorageCleanup.enforce(listOfNotNull(videoDir, audioDir, motionDir), Prefs.minFreeBytes(applicationContext))
        if (deleted > 0) {
            CamState.uploadStatus = "存储不足，已删最旧录像 $deleted 个"
        }
        uploader?.kick()
    }

    /** 纯音频 m4a 片段保存：音频计数 +1；仅音频模式下这一段就是本分钟的录制，另计录制时长 */
    private fun onAudioSegmentSaved(file: File, durMs: Long, isAudioOnlyMode: Boolean) {
        Prefs.addStatAudioSegment(applicationContext)
        if (isAudioOnlyMode) {
            CamState.segmentsThisSession++
            CamState.lastSavedName = file.name
            Prefs.addStatRecordMs(applicationContext, durMs)
        }
        val deleted = StorageCleanup.enforce(listOfNotNull(videoDir, audioDir, motionDir), Prefs.minFreeBytes(applicationContext))
        if (deleted > 0) {
            CamState.uploadStatus = "存储不足，已删最旧录像 $deleted 个"
        }
        uploader?.kick()
    }

    /** 变动片段（方框已烧进画面）保存：只触发上传，不计入普通视频/音频统计 */
    private fun onMotionClipSaved(file: File) {
        uploader?.kick()
    }

    fun switchCamera() {
        val e = engine
        if (e != null) {
            e.switchCamera()
        } else {
            val front = !Prefs.cameraFront(applicationContext)
            Prefs.setCameraFront(applicationContext, front)
            CamState.cameraLabel = if (front) "前置摄像头" else "后置摄像头"
        }
        syncEngineState()
    }

    /** 画质设置变更后调用：正在视频录制则收尾当前片段并按新画质重开视频流；仅音频/待机时下次视频录制生效 */
    fun applyQualityChange() {
        val e = engine ?: return
        if (e.isAudioOnly()) return
        e.restartForQualityChange()
        syncEngineState()
    }

    /** 画面变动片段单独保存开关：立即生效并持久化，下次开录沿用 */
    fun applyMotionSetting(enabled: Boolean) {
        Prefs.setMotionEnabled(applicationContext, enabled)
        engine?.setMotionEnabled(enabled)
        syncEngineState()
    }

    fun toggleRecording() {
        val e = engine ?: return
        if (e.recording) e.stopRecording() else e.startRecording()
        syncEngineState()
    }

    fun kickUpload() {
        uploader?.kick()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "记录仪", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        // 常驻只保留 WiFiLock（待机时也能响应状态查询）；CPU WakeLock 只在录制时持有
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "HomeCam::wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireRecordWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HomeCam::rec").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseRecordWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun registerNetCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    uploader?.kick()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        try {
            netCallback?.let {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            }
        } catch (_: Exception) {
        }
        netCallback = null
        try {
            uploader?.stop()
        } catch (_: Exception) {
        }
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        try {
            engine?.release()
        } catch (_: Exception) {
        }
        engine = null
        uploadOnly = false
        switching = false
        fgStarted = false
        fgType = 0
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        CamState.serviceRunning = false
        CamState.recording = false
        CamState.audioOnly = false
        audioOnlyMode = false
        CamState.sessionStartMs = 0L
        CamState.uploadingCount = 0
        CamState.cameraLabel = if (Prefs.cameraFront(applicationContext)) "前置摄像头" else "后置摄像头"
        CamState.lastError = ""
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
