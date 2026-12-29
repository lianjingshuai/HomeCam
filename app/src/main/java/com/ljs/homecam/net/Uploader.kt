package com.ljs.homecam.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.ljs.homecam.CamState
import com.ljs.homecam.NetInfo
import com.ljs.homecam.Prefs
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 上传器：把本地已录好的 mp4 按时间顺序逐个 PUT 到台式机 PC 服务端；
 * 上传成功才删本地；失败（没联网/电脑端连不上）保留，稍后重试（每 15 秒 + 联网事件 + 新片段保存时触发）。
 */
class Uploader(
    private val ctx: Context,
    private val dirProvider: () -> List<File>,
    private val onChanged: () -> Unit,
    private val onIdle: () -> Unit = {}
) {
    companion object {
        private const val UP_OK = 0
        private const val UP_NET = 1
        private const val UP_REJECTED = 2
        private const val UP_TIMEOUT = 3
    }
    @Volatile private var running = false
    private var thread: Thread? = null
    private val wake = LinkedBlockingQueue<Unit>()
    private val bytesTotal = AtomicLong(0)
    /** 上传失败/超时的文件短暂冷却：下一轮排到后面，避免坏文件或卡住的连接一直占着队头堵住其它文件 */
    private val cooldownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "hc-upload").apply {
            isDaemon = true
            start()
        }
        // 上传带宽采样：每秒统计一次写入字节数，做半衰平滑
        Thread({
            var lastBytes = 0L
            var lastT = android.os.SystemClock.elapsedRealtime()
            var ema = 0.0
            while (running) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running) break
                val now = android.os.SystemClock.elapsedRealtime()
                val cur = bytesTotal.get()
                val dt = (now - lastT).coerceAtLeast(1)
                val inst = ((cur - lastBytes) * 1000.0 / dt).coerceAtLeast(0.0)
                lastBytes = cur
                lastT = now
                ema = if (cur == lastBytes && inst <= 0.0) 0.0 else ema * 0.5 + inst * 0.5
                if (inst <= 0.0) ema *= 0.5
                CamState.uploadBps = ema.toLong()
            }
            CamState.uploadBps = 0L
        }, "hc-bw").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        CamState.uploadBps = 0L
        wake.offer(Unit)
        thread?.interrupt()
    }

    fun kick() {
        wake.offer(Unit)
    }

    private fun loop() {
        while (running) {
            try {
                val base = Prefs.pcUrl(ctx)
                if (base.isNotEmpty()) {
                    // 每轮先向电脑端注册/心跳（上报设备名、Tailscale IP、端口），再上传待传文件
                    registerDevice(base)
                    uploadPending()
                } else {
                    val pending = listPending().size
                    CamState.pendingUploads = pending
                    if (pending > 0 && CamState.uploadStatus != "未配置电脑地址") {
                        CamState.uploadStatus = "未配置电脑地址"
                    }
                }
            } catch (_: Exception) {
            }
            if (!running) break
            try {
                wake.poll(15, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** 向电脑端注册本机（设备名 / Tailscale IP / 端口 / 唯一 ID），电脑端返回分配的存储文件夹名 */
    private fun registerDevice(base: String) {
        var c: HttpURLConnection? = null
        try {
            val qs = StringBuilder()
            qs.append("client=").append(enc(Prefs.deviceId(ctx)))
            qs.append("&device=").append(enc(Prefs.uploadFolder(ctx)))
            qs.append("&label=").append(enc(Prefs.deviceName(ctx)))
            qs.append("&port=").append(Prefs.PORT)
            NetInfo.tailscaleIp()?.let { qs.append("&ip=").append(enc(it)) }
            val conn = URL(base.trimEnd('/') + "/register?" + qs).openConnection() as HttpURLConnection
            c = conn
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.requestMethod = "GET"
            if (conn.responseCode == 200) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val folder = JSONObject(body).optString("folder", "")
                if (folder.isNotEmpty() && folder != Prefs.serverFolder(ctx)) {
                    Prefs.setServerFolder(ctx, folder)
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                c?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun isOnline(): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val n = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(n) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    /** 兜底：把 1.0.38 误用空格命名的本地文件改回下划线格式（电脑端只认下划线/字母数字），避免传不上去 */
    private fun migrateSpaceNames(dir: File) {
        val arr = dir.listFiles { f ->
            f.isFile && !f.name.startsWith(".") &&
                    (f.name.endsWith(".mp4") || f.name.endsWith(".m4a")) && f.name.contains(' ')
        } ?: return
        for (f in arr) {
            val target = f.name.replace(' ', '_')
            val dot = target.lastIndexOf('.')
            val base = if (dot > 0) target.substring(0, dot) else target
            val ext = if (dot > 0) target.substring(dot) else ""
            var dst = File(dir, target)
            var i = 2
            while (dst.exists()) {
                dst = File(dir, "${base}_$i$ext")
                i++
            }
            try {
                f.renameTo(dst)
            } catch (_: Exception) {
            }
        }
    }

    private fun listPending(): List<File> {
        val out = ArrayList<File>()
        for (dir in dirProvider()) {
            migrateSpaceNames(dir)
            val arr = dir.listFiles { f ->
                f.isFile && !f.name.startsWith(".") &&
                        (f.name.endsWith(".mp4") || f.name.endsWith(".m4a"))
            } ?: continue
            out.addAll(arr)
        }
        val now = System.currentTimeMillis()
        out.sortWith(compareBy<File> {
            val until = cooldownUntil[it.name] ?: 0L
            if (until > now) 1 else 0
        }.thenBy { it.name })
        return out
    }

    private fun uploadPending() {
        val files = listPending()
        CamState.pendingUploads = files.size
        if (files.isEmpty()) {
            if (CamState.uploadStatus.startsWith("等待") || CamState.uploadStatus.startsWith("上传") || CamState.uploadStatus.startsWith("电脑端")) {
                CamState.uploadStatus = ""
            }
            onChanged()
            try {
                onIdle()
            } catch (_: Exception) {
            }
            return
        }
        if (!isOnline()) {
            CamState.uploadStatus = "等待联网（待上传 ${files.size} 个）"
            onChanged()
            return
        }
        val base = Prefs.pcUrl(ctx)
        if (base.isEmpty()) {
            CamState.pendingUploads = files.size
            CamState.uploadStatus = "未配置电脑地址（待上传 ${files.size} 个）"
            onChanged()
            return
        }
        val queue = ConcurrentLinkedQueue(files)
        val netFailed = AtomicBoolean(false)
        val rejected = java.util.concurrent.atomic.AtomicInteger(0)
        val workers = minOf(3, files.size)
        val active = java.util.concurrent.atomic.AtomicInteger(0)
        CamState.uploadStatus = "上传中 ${files.size} 个（${workers} 路并行）…"
        onChanged()
        val threads = ArrayList<Thread>()
        for (i in 0 until workers) {
            val t = Thread({
                while (running && !netFailed.get()) {
                    val f = queue.poll() ?: break
                    active.incrementAndGet()
                    CamState.uploadingCount = active.get()
                    onChanged()
                    val res = uploadOneWithTimeout(base, f)
                    active.decrementAndGet()
                    CamState.uploadingCount = active.get()
                    when (res) {
                        UP_OK -> {
                            try {
                                f.delete()
                            } catch (_: Exception) {
                            }
                            cooldownUntil.remove(f.name)
                            synchronized(CamState) { CamState.uploadedCount++ }
                            if (f.name.contains("_motion")) {
                                Prefs.addStatUploadedMotion(ctx)
                            } else {
                                Prefs.addStatUploaded(ctx, f.name.endsWith(".m4a"))
                            }
                            CamState.pendingUploads = listPending().size
                            CamState.uploadStatus = "已上传 ${f.name}（待上传 ${CamState.pendingUploads} 个）"
                            onChanged()
                        }
                        UP_REJECTED -> {
                            // 电脑端明确返回错误（如个别文件被占用/损坏）：跳过它继续传后面的，避免一个坏文件堵住整队
                            rejected.incrementAndGet()
                            cooldownUntil[f.name] = System.currentTimeMillis() + 120_000L
                            CamState.uploadStatus = "上传失败已跳过：${f.name}（稍后重试）"
                            onChanged()
                        }
                        UP_TIMEOUT -> {
                            // 单个文件上传卡死超时：跳过继续传后面的，冷却后再重试，避免连接半死堵住整队
                            rejected.incrementAndGet()
                            cooldownUntil[f.name] = System.currentTimeMillis() + 120_000L
                            CamState.uploadStatus = "上传超时已跳过：${f.name}（稍后重试）"
                            onChanged()
                        }
                        else -> {
                            // 连不上电脑端：停止本轮，稍后统一重试
                            netFailed.set(true)
                            break
                        }
                    }
                }
            }, "hc-up-$i")
            t.isDaemon = true
            t.start()
            threads.add(t)
        }
        for (t in threads) {
            try {
                t.join()
            } catch (_: InterruptedException) {
            }
        }
        CamState.uploadingCount = 0
        val remain = listPending().size
        CamState.pendingUploads = remain
        CamState.uploadStatus = when {
            remain == 0 -> "全部已上传"
            netFailed.get() -> "电脑端连不上/上传失败，稍后重试（待上传 $remain 个）"
            rejected.get() > 0 -> "有 ${rejected.get()} 个文件上传失败，稍后重试（待上传 $remain 个）"
            else -> "待上传 $remain 个"
        }
        onChanged()
        if (remain == 0) {
            try {
                onIdle()
            } catch (_: Exception) {
            }
        }
    }

    private fun sha256Hex(f: File): String? {
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            FileInputStream(f).use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val d = md.digest()
            val sb = StringBuilder(d.size * 2)
            for (b in d) sb.append(String.format("%02x", b))
            sb.toString()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 给单文件上传加硬超时：连接半开/写入卡死时不让 worker 永久卡住。
     * 慢网容忍：按最小 8KB/s 估算上传耗时再留 30 秒余量（1.9MB≈4.5 分钟，最大 10 分钟）；
     * 超时时会主动断开底层连接，避免旧线程后台继续传、和新一轮重试抢带宽。
     */
    private fun uploadOneWithTimeout(base: String, f: File): Int {
        val result = java.util.concurrent.atomic.AtomicInteger(-1)
        val connRef = java.util.concurrent.atomic.AtomicReference<HttpURLConnection?>(null)
        val timedOut = AtomicBoolean(false)
        val t = Thread({
            result.set(uploadOne(base, f, connRef, timedOut))
        }, "hc-up-file")
        t.isDaemon = true
        t.start()
        val timeoutMs = (30_000L + f.length() * 1000L / (8 * 1024L)).coerceIn(180_000L, 600_000L)
        try {
            t.join(timeoutMs)
        } catch (_: InterruptedException) {
        }
        val r = result.get()
        if (r >= 0) return r
        timedOut.set(true)
        try {
            t.interrupt()
        } catch (_: Exception) {
        }
        try {
            connRef.get()?.disconnect()
        } catch (_: Exception) {
        }
        try {
            t.join(1500)
        } catch (_: InterruptedException) {
        }
        val r2 = result.get()
        return if (r2 >= 0) r2 else UP_TIMEOUT
    }

    /** 返回 UP_OK / UP_REJECTED（电脑端返回了 HTTP 响应但失败）/ UP_TIMEOUT（卡死/超时）/ UP_NET（连接失败） */
    private fun uploadOne(
        base: String,
        f: File,
        connRef: java.util.concurrent.atomic.AtomicReference<HttpURLConnection?>,
        outerTimedOut: AtomicBoolean
    ): Int {
        var conn: HttpURLConnection? = null
        var uploading = true
        val lastProgress = AtomicLong(System.currentTimeMillis())
        val watchdogFired = AtomicBoolean(false)
        var watchdog: Thread? = null
        try {
            // 上传前计算 SHA-256 带给电脑端校验并存档，防传输/落盘后被改动而不自知
            val sha = sha256Hex(f) ?: return UP_NET
            val qs = StringBuilder()
            qs.append("name=").append(enc(f.name))
            qs.append("&device=").append(enc(Prefs.uploadFolder(ctx)))
            qs.append("&client=").append(enc(Prefs.deviceId(ctx)))
            qs.append("&label=").append(enc(Prefs.deviceName(ctx)))
            qs.append("&port=").append(Prefs.PORT)
            if (f.name.contains("_motion")) qs.append("&type=motion")
            NetInfo.tailscaleIp()?.let { qs.append("&ip=").append(enc(it)) }
            val url = URL(base.trimEnd('/') + "/upload?" + qs)
            val c = url.openConnection() as HttpURLConnection
            conn = c
            connRef.set(c)
            if (outerTimedOut.get()) {
                try {
                    c.disconnect()
                } catch (_: Exception) {
                }
                return UP_TIMEOUT
            }
            c.requestMethod = "PUT"
            c.connectTimeout = 15000
            c.readTimeout = 45000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setRequestProperty("X-Content-Sha256", sha)
            c.setFixedLengthStreamingMode(f.length())
            // 写入阶段看门狗：60 秒没有任何写入进展（链路卡死）就断开连接，稍后重试
            watchdog = Thread({
                while (uploading) {
                    try {
                        Thread.sleep(5000)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (uploading && System.currentTimeMillis() - lastProgress.get() > 60_000) {
                        watchdogFired.set(true)
                        try {
                            c.disconnect()
                        } catch (_: Exception) {
                        }
                        break
                    }
                }
            }, "hc-up-wd").apply {
                isDaemon = true
                start()
            }
            lastProgress.set(System.currentTimeMillis())
            FileInputStream(f).use { inp ->
                c.outputStream.use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        bytesTotal.addAndGet(n.toLong())
                        lastProgress.set(System.currentTimeMillis())
                    }
                    out.flush()
                }
            }
            // 请求体已发完：停掉写入看门狗，等响应阶段只受 readTimeout 约束，
            // 避免电脑端其实已存好文件、只是响应慢一点就被误判超时并重复上传
            uploading = false
            try {
                watchdog?.interrupt()
            } catch (_: Exception) {
            }
            lastProgress.set(System.currentTimeMillis())
            val code = c.responseCode
            val body = try {
                (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            } catch (_: Exception) {
                ""
            }
            if (code in 200..299 && body.contains("OK")) return UP_OK
            return if (code > 0) UP_REJECTED else UP_NET
        } catch (_: Exception) {
            return if (outerTimedOut.get() || watchdogFired.get()) UP_TIMEOUT else UP_NET
        } finally {
            uploading = false
            try {
                watchdog?.interrupt()
            } catch (_: Exception) {
            }
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
