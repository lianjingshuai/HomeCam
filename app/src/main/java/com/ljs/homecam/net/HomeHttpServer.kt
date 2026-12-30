package com.ljs.homecam.net

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.ljs.homecam.CamService
import com.ljs.homecam.CamState
import com.ljs.homecam.KeepAliveJobService
import com.ljs.homecam.NetInfo
import com.ljs.homecam.Prefs
import com.ljs.homecam.cam.RecorderEngine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * 录制端内置 HTTP 服务（Tailscale 内网访问）：
 *  GET /ping          存活探测
 *  GET /status        录制状态 JSON（含电量、录制/上传统计等，多手机页面按此显示每台手机的数据）
 *  GET /control?action=start_video|start_audio|stop|switch_camera|set_quality[&quality=saver|standard|fhd]|set_motion[&enabled=1|0]  远程控制录制/画质/变动片段保存开关（Tailscale 内网内受信任查看端）
 *  GET /files         本机缓存列表 JSON（?type=audio 音频 m4a / ?type=motion 变动片段 mp4，默认视频）
 *  GET /file?name=xx  下载/播放缓存（支持 Range，VideoView 拖动需要；?type=audio|motion）
 *  GET /live.mjpg     实时画面（MJPEG，旧版查看端兼容保留）
 *  GET /live.h264     实时画面（复用录像编码器的 H.264/HEVC 低延迟流，30fps）
 *  GET /live.pcm      实时声音（24kHz 单声道 16bit PCM）
 */
class HomeHttpServer(
    private val port: Int,
    private val videoDir: () -> File,
    private val audioDir: () -> File,
    private val motionDir: () -> File,
    private val engine: () -> RecorderEngine?,
    private val ctx: Context
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        if (running) return
        running = true
        Thread({
            while (running) {
                val ip = findTailscaleIp()
                if (ip == null) {
                    // Tailscale 还没连上：不监听任何网卡（防止在公司/公共 WiFi 的局域网里被直接访问），等它上线再绑
                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                var ss: ServerSocket? = null
                try {
                    ss = ServerSocket()
                    ss.reuseAddress = true
                    // 只绑定 Tailscale 网卡 IP（100.64.0.0/10），非 Tailscale 网络（公司 WiFi/局域网）连不上
                    ss.bind(InetSocketAddress(ip, port))
                    serverSocket = ss
                    ss.soTimeout = 5000
                    Log.i(TAG, "listening on $ip:$port")
                    while (running) {
                        val sock = try {
                            ss.accept()
                        } catch (_: java.net.SocketTimeoutException) {
                            // 定期检查 Tailscale IP 是否还在（VPN 重启/切换），不在了就重绑
                            if (findTailscaleIp() != ip) break
                            continue
                        } catch (e: Exception) {
                            if (!running) break
                            // Tailscale 断开/重连时旧套接字会失效：必须跳出内层循环，关闭后重新按最新 IP 绑定，
                            // 否则会一直对着失效的 ServerSocket 空转，8080 永远不可达
                            Log.w(TAG, "accept failed, rebind: ${e.message}")
                            break
                        }
                        pool.execute {
                            try {
                                handle(sock)
                            } catch (_: Exception) {
                            } finally {
                                try {
                                    sock.close()
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try {
                        ss?.close()
                    } catch (_: Exception) {
                    }
                    if (serverSocket === ss) serverSocket = null
                }
                if (!running) break
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "hc-http").apply {
            isDaemon = true
            start()
        }
    }

    /** 找本机 Tailscale 网卡 IPv4（100.64.0.0/10 网段）；没有则返回 null */
    private fun findTailscaleIp(): String? = NetInfo.tailscaleIp()

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        pool.shutdownNow()
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) return sb.toString()
        }
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 20000
        try {
            sock.tcpNoDelay = true
        } catch (_: Exception) {
        }
        val inp = sock.getInputStream()
        val out = sock.getOutputStream()
        val reqLine = readLine(inp) ?: return
        val parts = reqLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val target = parts[1]
        val headers = HashMap<String, String>()
        while (true) {
            val l = readLine(inp) ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val qIdx = target.indexOf('?')
        val path = if (qIdx >= 0) target.substring(0, qIdx) else target
        val query = if (qIdx >= 0) target.substring(qIdx + 1) else ""
        when (path) {
            "/ping" -> respond(out, 200, "text/plain; charset=utf-8", "pong".toByteArray())
            "/status" -> respond(out, 200, "application/json; charset=utf-8", statusJson().toByteArray())
            "/control" -> handleControl(out, queryParam(query, "action"), queryParam(query, "quality"), queryParam(query, "enabled"))
            "/files" -> {
                val type = (queryParam(query, "type") ?: "video").let { if (it == "audio" || it == "motion") it else "video" }
                val off = queryParam(query, "offset")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val lim = queryParam(query, "limit")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val (body, total) = filesJson(type, off, lim)
                respondTotal(out, body.toByteArray(), total)
            }
            "/file" -> {
                val type = (queryParam(query, "type") ?: "video").let { if (it == "audio" || it == "motion") it else "video" }
                serveFile(out, method, headers, queryParam(query, "name"), type)
            }
            "/live.mjpg" -> serveMjpeg(sock, out)
            "/live.h264" -> serveLiveH264(sock, out)
            "/live.pcm" -> serveLivePcm(sock, out)
            else -> respond(out, 404, "text/plain; charset=utf-8", "not found".toByteArray())
        }
    }

    private fun queryParam(query: String, key: String): String? {
        for (kv in query.split("&")) {
            val i = kv.indexOf('=')
            if (i <= 0) continue
            if (kv.substring(0, i) == key) {
                return try {
                    URLDecoder.decode(kv.substring(i + 1), "UTF-8")
                } catch (_: Exception) {
                    kv.substring(i + 1)
                }
            }
        }
        return null
    }

    private fun respondTotal(out: OutputStream, body: ByteArray, total: Int) {
        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
                "X-Total-Count: $total\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val status = when (code) {
            200 -> "OK"
            206 -> "Partial Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            503 -> "Service Unavailable"
            else -> "OK"
        }
        val head = "HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun respondJson(out: OutputStream, code: Int, obj: JSONObject) {
        respond(out, code, "application/json; charset=utf-8", obj.toString().toByteArray())
    }

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /**
     * 远程控制（其他手机在控制页面点击本机卡片上的录制按钮时调用）：
     *  GET /control?action=start_video|start_audio|stop|switch_camera|set_quality[&quality=saver|standard|fhd]
     *  返回 {"ok":true,"action":"..."} 或 {"ok":false,"error":"..."}
     */
    private fun handleControl(out: OutputStream, action: String?, quality: String? = null, motion: String? = null) {
        val a = (action ?: "").trim()
        if (CamService.instance == null) {
            respondJson(out, 503, JSONObject().put("ok", false).put("error", "手机端录制服务未运行"))
            return
        }
        when (a) {
            "start_video", "start_audio" -> {
                val audioMode = a == "start_audio"
                val need = if (audioMode) {
                    listOf(Manifest.permission.RECORD_AUDIO)
                } else {
                    listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                }
                val lack = need.any { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                if (lack) {
                    respondJson(
                        out, 200, JSONObject().put("ok", false).put(
                            "error",
                            "手机端未授权" + (if (audioMode) "麦克风" else "相机/麦克风") + "权限，请先在手机上打开 App 授权"
                        )
                    )
                    return
                }
                Prefs.setRecordMode(ctx, if (audioMode) "audio" else "video")
                Prefs.setRecordingDesired(ctx, true)
                mainHandler.post {
                    val s = CamService.instance ?: return@post
                    try {
                        KeepAliveJobService.schedule(ctx)
                        val eng = s.engine
                        when {
                            eng == null -> s.startRecordingAgain()
                            eng.isAudioOnly() != audioMode -> s.switchRecordingMode(audioMode)
                            !eng.recording -> eng.startRecording()
                        }
                    } catch (_: Exception) {
                    }
                }
                respondJson(out, 200, JSONObject().put("ok", true).put("action", a))
            }
            "stop" -> {
                Prefs.setRecordingDesired(ctx, false)
                mainHandler.post {
                    try {
                        CamService.instance?.stopRecordingAndKeepUpload()
                    } catch (_: Exception) {
                    }
                }
                respondJson(out, 200, JSONObject().put("ok", true).put("action", a))
            }
            "switch_camera" -> {
                if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    respondJson(out, 200, JSONObject().put("ok", false).put("error", "手机端未授权相机权限"))
                    return
                }
                mainHandler.post {
                    try {
                        CamService.instance?.switchCamera()
                    } catch (_: Exception) {
                    }
                }
                respondJson(out, 200, JSONObject().put("ok", true).put("action", a))
            }
            "set_quality" -> {
                val q = (quality ?: "").trim()
                if (!Prefs.isVideoQuality(q)) {
                    respondJson(out, 400, JSONObject().put("ok", false).put("error", "画质参数错误"))
                    return
                }
                Prefs.setVideoQuality(ctx, q)
                mainHandler.post {
                    try {
                        CamService.instance?.applyQualityChange()
                    } catch (_: Exception) {
                    }
                }
                respondJson(out, 200, JSONObject().put("ok", true).put("action", a).put("quality", q))
            }
            "set_motion" -> {
                val raw = (motion ?: "").trim().lowercase()
                val on = when (raw) {
                    "1", "true", "on" -> true
                    "0", "false", "off" -> false
                    else -> null
                }
                if (on == null) {
                    respondJson(out, 400, JSONObject().put("ok", false).put("error", "开关参数错误"))
                    return
                }
                mainHandler.post {
                    try {
                        CamService.instance?.applyMotionSetting(on)
                    } catch (_: Exception) {
                    }
                }
                respondJson(out, 200, JSONObject().put("ok", true).put("action", a).put("enabled", on))
            }
            else -> respondJson(out, 400, JSONObject().put("ok", false).put("error", "未知操作"))
        }
    }

    private fun countMedia(dir: File, ext: String): Int {
        return try {
            dir.listFiles { f -> f.isFile && !f.name.startsWith(".") && f.name.endsWith(ext) }?.size ?: 0
        } catch (_: Exception) {
            0
        }
    }

    /** 目录内全部文件字节数（含正在写入的隐藏临时分段），用于统计本地缓存占用空间 */
    private fun dirUsedBytes(dir: File): Long {
        return try {
            dir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun statusJson(): String {
        val eng = engine()
        val dir = videoDir()
        val free = try {
            android.os.StatFs(dir.absolutePath).availableBytes
        } catch (_: Exception) {
            0L
        }
        val j = JSONObject()
        j.put("recording", eng?.recording ?: false)
        j.put("audioOnly", eng?.isAudioOnly() ?: false)
        val nowMs = System.currentTimeMillis()
        val elapsed = if (eng?.recording == true && eng.sessionStartMs > 0) {
            ((nowMs - eng.sessionStartMs) / 1000).coerceAtLeast(0)
        } else 0L
        j.put("elapsedSec", elapsed)
        j.put("elapsedText", fmtDuration(elapsed))
        val segStart = eng?.segmentStartMs ?: 0L
        val pendingMs = if (eng?.recording == true && segStart > 0) (nowMs - segStart).coerceAtLeast(0) else 0L
        j.put("cumSec", (Prefs.statRecordMs(ctx) + pendingMs) / 1000)
        j.put("videoSegments", Prefs.statVideoSegments(ctx))
        j.put("audioSegments", Prefs.statAudioSegments(ctx))
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val vdir = CamService.instance?.videoDir ?: File(base, "videos")
        val adir = CamService.instance?.audioDir ?: File(base, "audio")
        val mdir = CamService.instance?.motionDir ?: File(base, "motion")
        j.put("pendingVideo", countMedia(vdir, ".mp4"))
        j.put("pendingAudio", countMedia(adir, ".m4a"))
        j.put("pendingMotion", countMedia(mdir, ".mp4"))
        j.put("usedBytes", dirUsedBytes(vdir) + dirUsedBytes(adir) + dirUsedBytes(mdir))
        j.put("uploadingCount", CamState.uploadingCount)
        j.put("uploadBps", CamState.uploadBps)
        j.put("uploadedVideo", Prefs.statUploadedVideo(ctx))
        j.put("uploadedAudio", Prefs.statUploadedAudio(ctx))
        j.put("uploadedMotion", Prefs.statUploadedMotion(ctx))
        j.put("freeBytes", free)
        val frontNow = eng?.facingFront ?: Prefs.cameraFront(ctx)
        j.put("camera", if (frontNow) "front" else "back")
        j.put("segmentsThisSession", CamState.segmentsThisSession)
        j.put("pendingUploads", CamState.pendingUploads)
        j.put("uploadedCount", CamState.uploadedCount)
        j.put("uploadStatus", CamState.uploadStatus)
        j.put("lastError", eng?.lastError ?: "")
        j.put("videoCodec", eng?.videoCodecName ?: "")
        j.put("quality", Prefs.videoQuality(ctx))
        j.put("motionEnabled", eng?.motionEnabled ?: Prefs.motionEnabled(ctx))
        val ls = eng?.liveStats()
        j.put("liveSeq", ls?.first ?: 0L)
        j.put("liveError", ls?.second ?: "")
        j.put("liveClients", eng?.liveWatchers() ?: 0)
        j.put("liveAudioClients", eng?.liveAudioWatchers() ?: 0)
        j.put("liveVideoClients", eng?.liveVideoWatchers() ?: 0)
        val bi = batteryInfo()
        j.put("battery", bi.pct)
        j.put("charging", bi.charging)
        j.put("chargingFull", bi.full)
        j.put("chargeW", bi.watts)
        return j.toString()
    }

    private data class BatteryInfo(val pct: Int, val charging: Boolean, val full: Boolean, val watts: Double)

    private fun batteryInfo(): BatteryInfo {
        var pct = -1
        var charging = false
        var full = false
        var watts = -1.0
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (p in 0..100) pct = p
            val sticky = try {
                ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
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
                        // 电流 µA × 电压 mV = 1e-9 W（取绝对值：部分机型充电电流为负）
                        val w = kotlin.math.abs(curUa.toDouble()) * voltageMv / 1_000_000_000.0
                        if (w in 0.05..300.0) watts = Math.round(w * 10.0) / 10.0
                    }
                }
            }
        } catch (_: Exception) {
        }
        return BatteryInfo(pct, charging, full, watts)
    }

    private fun filesJson(type: String, offset: Int = 0, limit: Int = 0): Pair<String, Int> {
        val audio = type == "audio"
        val dir = when (type) {
            "audio" -> audioDir()
            "motion" -> motionDir()
            else -> videoDir()
        }
        val ext = if (audio) ".m4a" else ".mp4"
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(ext) && !f.name.startsWith(".") }
            ?: emptyArray()
        val sorted = files.sortedByDescending { it.name }
        val total = sorted.size
        val page = when {
            limit > 0 -> sorted.drop(offset).take(limit)
            offset > 0 -> sorted.drop(offset)
            else -> sorted
        }
        val arr = JSONArray()
        for (f in page) {
            arr.put(
                JSONObject()
                    .put("name", f.name)
                    .put("size", f.length())
                    .put("mtime", f.lastModified())
            )
        }
        return Pair(arr.toString(), total)
    }

    private fun serveFile(out: OutputStream, method: String, headers: Map<String, String>, name: String?, type: String = "video") {
        if (name == null || name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains("..")) {
            respond(out, 400, "text/plain", "bad name".toByteArray())
            return
        }
        val audio = type == "audio"
        val wantExt = if (audio) ".m4a" else ".mp4"
        val dir = when (type) {
            "audio" -> audioDir()
            "motion" -> motionDir()
            else -> videoDir()
        }
        val f = File(dir, name)
        if (!f.isFile || !name.endsWith(wantExt)) {
            respond(out, 404, "text/plain", "not found".toByteArray())
            return
        }
        val total = f.length()
        var start = 0L
        var end = total - 1
        var partial = false
        val range = headers["range"]
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val s = spec.substring(0, dash).trim()
                val e = spec.substring(dash + 1).trim()
                try {
                    if (s.isEmpty()) {
                        val n = e.toLong()
                        start = maxOf(0L, total - n)
                        end = total - 1
                    } else {
                        start = s.toLong()
                        end = if (e.isNotEmpty()) e.toLong() else total - 1
                    }
                    if (start < 0) start = 0
                    if (end >= total) end = total - 1
                    if (end < start) end = start
                    partial = true
                } catch (_: Exception) {
                    start = 0
                    end = total - 1
                    partial = false
                }
            }
        }
        val len = if (total <= 0) 0 else (end - start + 1)
        val sb = StringBuilder()
        sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: " + (if (audio) "audio/mp4" else "video/mp4") + "\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Length: $len\r\n")
        if (partial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray())
        out.flush()
        if (method == "HEAD" || len <= 0) return
        try {
            FileInputStream(f).use { fis ->
                fis.channel.position(start)
                val buf = ByteArray(64 * 1024)
                var remain = len
                while (remain > 0) {
                    val want = minOf(buf.size.toLong(), remain).toInt()
                    val n = fis.read(buf, 0, want)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remain -= n
                }
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun serveMjpeg(sock: Socket, out: OutputStream) {
        val eng = engine()
        if (eng == null || eng.isAudioOnly()) {
            respond(out, 503, "text/plain", "no engine".toByteArray())
            return
        }
        try {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                        "Cache-Control: no-cache\r\nPragma: no-cache\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
            )
            out.flush()
        } catch (_: Exception) {
            return
        }
        var lastSeq = -1L
        var idleSince = SystemClock.elapsedRealtime()
        eng.addLiveClient()
        try {
            while (running && !sock.isClosed) {
                val pair = eng.awaitLiveFrame(lastSeq, 1000)
                val seq = pair.first
                val jpg = pair.second
                lastSeq = seq
                if (jpg == null) {
                    if (engine() !== eng || SystemClock.elapsedRealtime() - idleSince > 60_000) break
                    continue
                }
                idleSince = SystemClock.elapsedRealtime()
                try {
                    // 合并成一次写出，减少分片发送在慢速中转链路上的延迟
                    val head = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray()
                    val pkt = ByteArray(head.size + jpg.size + 2)
                    System.arraycopy(head, 0, pkt, 0, head.size)
                    System.arraycopy(jpg, 0, pkt, head.size, jpg.size)
                    pkt[head.size + jpg.size] = '\r'.code.toByte()
                    pkt[head.size + jpg.size + 1] = '\n'.code.toByte()
                    out.write(pkt)
                    out.flush()
                } catch (_: Exception) {
                    break
                }
            }
        } finally {
            eng.removeLiveClient()
        }
    }

    /**
     * 低延迟实时视频流：
     *  每包 14 字节头 [type(1)][len(4,大端)][ptsUs(8,大端)][flags(1)] + 负载
     *  type=1 编码格式（mime、宽高、csd-0..），type=2 编码帧（flags bit0=关键帧）
     */
    private fun serveLiveH264(sock: Socket, out: OutputStream) {
        val eng = engine()
        if (eng == null || eng.isAudioOnly()) {
            respond(out, 503, "text/plain", "no engine".toByteArray())
            return
        }
        try {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/octet-stream\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
            )
            out.flush()
        } catch (_: Exception) {
            return
        }
        val client = eng.subscribeLiveVideo()
        try {
            while (running && !sock.isClosed) {
                val p = eng.awaitLiveVideo(client, 1000)
                if (p == null) {
                    if (engine() !== eng || eng.isLiveVideoClosed(client)) break
                    continue
                }
                val len = p.data.size
                val pkt = ByteArray(14 + len)
                pkt[0] = p.type.toByte()
                pkt[1] = (len ushr 24).toByte()
                pkt[2] = (len ushr 16).toByte()
                pkt[3] = (len ushr 8).toByte()
                pkt[4] = len.toByte()
                val pts = p.ptsUs
                for (k in 0 until 8) pkt[5 + k] = (pts ushr (56 - 8 * k)).toByte()
                pkt[13] = p.flags.toByte()
                System.arraycopy(p.data, 0, pkt, 14, len)
                try {
                    out.write(pkt)
                    out.flush()
                } catch (_: Exception) {
                    break
                }
            }
        } finally {
            eng.unsubscribeLiveVideo(client)
        }
    }

    private fun serveLivePcm(sock: Socket, out: OutputStream) {
        val eng = engine()
        if (eng == null) {
            respond(out, 503, "text/plain", "no engine".toByteArray())
            return
        }
        try {
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                        "Content-Type: audio/L16; rate=24000; channels=1\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
            )
            out.flush()
        } catch (_: Exception) {
            return
        }
        var pos = eng.liveAudioPosition()
        var idleSince = SystemClock.elapsedRealtime()
        eng.addLiveAudioClient()
        try {
            while (running && !sock.isClosed) {
                val r = eng.awaitLiveAudio(pos, 8192, 1000)
                pos = r.first
                val data = r.second
                if (data == null) {
                    if (engine() !== eng || SystemClock.elapsedRealtime() - idleSince > 60_000) break
                    continue
                }
                idleSince = SystemClock.elapsedRealtime()
                try {
                    out.write(data)
                    out.flush()
                } catch (_: Exception) {
                    break
                }
            }
        } finally {
            eng.removeLiveAudioClient()
        }
    }

    companion object {
        private const val TAG = "HomeCamHttp"

        fun fmtDuration(sec: Long): String {
            val h = sec / 3600
            val m = (sec % 3600) / 60
            val s = sec % 60
            return String.format("%02d:%02d:%02d", h, m, s)
        }
    }
}
