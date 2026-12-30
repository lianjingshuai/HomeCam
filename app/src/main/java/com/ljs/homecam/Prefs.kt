package com.ljs.homecam

import android.content.Context
import java.util.UUID

object Prefs {
    /** 录制端本机 HTTP 服务端口（固定，无需配置） */
    const val PORT = 8080
    const val DEFAULT_PC_PORT = 8090

    private fun sp(c: Context) = c.getSharedPreferences("homecam", Context.MODE_PRIVATE)

    fun port(c: Context): Int = PORT

    // ---------- 电脑端地址（App 里可配置，开源版不写死） ----------

    /** 电脑端地址，如 http://100.64.1.23:8090；未配置返回 "" */
    fun pcUrl(c: Context): String = sp(c).getString("pc_url", "") ?: ""

    fun setPcUrl(c: Context, url: String) = sp(c).edit().putString("pc_url", url).apply()

    /** 把用户输入整理成标准 http://host:port 形式；空字符串返回 "" */
    fun normalizePcUrl(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "http://$s"
        val schemeEnd = s.indexOf("://") + 3
        val scheme = s.substring(0, schemeEnd).lowercase()
        val rest = s.substring(schemeEnd)
        val slash = rest.indexOf('/')
        var host = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash).trimEnd('/') else ""
        if (host.isEmpty()) return ""
        val hasPort = if (host.startsWith("[")) host.contains("]:") else host.contains(":")
        if (!hasPort) host += ":$DEFAULT_PC_PORT"
        return scheme + host + path
    }

    // ---------- 本机设备身份（开源版动态注册，不再写死手机列表） ----------

    /** 设备显示名称（用户可改，默认机型名） */
    fun deviceName(c: Context): String {
        val saved = sp(c).getString("device_name", "") ?: ""
        if (saved.isNotBlank()) return saved.trim()
        val m = (android.os.Build.MODEL ?: "").trim()
        return if (m.isNotEmpty()) m else "Android"
    }

    fun setDeviceName(c: Context, name: String) = sp(c).edit().putString("device_name", name.trim()).apply()

    /** 设备唯一 ID（首次生成后固定；电脑端据此区分同名手机） */
    @Synchronized
    fun deviceId(c: Context): String {
        val cur = sp(c).getString("device_id", "") ?: ""
        if (cur.isNotEmpty()) return cur
        val gen = UUID.randomUUID().toString().replace("-", "").take(8)
        sp(c).edit().putString("device_id", gen).commit()
        return gen
    }

    /** 请求电脑端使用的文件夹名（由设备名清理得到；电脑端若发现重名会分配后缀） */
    fun deviceFolderRequest(c: Context): String {
        val cleaned = deviceName(c).replace(" ", "")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_', '-')
        return if (cleaned.isEmpty()) "phone" else cleaned.take(32)
    }

    /** 电脑端实际分配的文件夹名（注册后由电脑端返回并保存） */
    fun serverFolder(c: Context): String = sp(c).getString("server_folder", "") ?: ""
    fun setServerFolder(c: Context, folder: String) = sp(c).edit().putString("server_folder", folder).apply()

    fun uploadFolder(c: Context): String {
        val f = serverFolder(c)
        return if (f.isNotEmpty()) f else deviceFolderRequest(c)
    }

    /** 上次从电脑端拉到的手机列表 JSON（电脑端暂时连不上时仍可显示列表） */
    fun devicesCache(c: Context): String = sp(c).getString("devices_cache", "") ?: ""
    fun setDevicesCache(c: Context, json: String) = sp(c).edit().putString("devices_cache", json).apply()

    fun minFreeBytes(c: Context): Long =
        sp(c).getLong("min_free_mb", 500L) * 1024L * 1024L

    /** 是否处于「录制中」：用户点了「开始录制」置 true、点「停止录制」置 false。
     *  默认 false —— 打开 App 不占用摄像头，只有点开始录制才开相机。 */
    fun recordingDesired(c: Context): Boolean = sp(c).getBoolean("recording_desired", false)
    fun setRecordingDesired(c: Context, on: Boolean) = sp(c).edit().putBoolean("recording_desired", on).apply()

    /** 录制模式："video"（视频+声音+纯音频）或 "audio"（仅录音频，不开相机，省电省空间） */
    fun recordMode(c: Context): String = sp(c).getString("record_mode", "video") ?: "video"
    fun setRecordMode(c: Context, mode: String) = sp(c).edit().putString("record_mode", mode).apply()

    /**
     * 录制画质（三档）：
     *  - "saver" 省流量（原标准）：600kbps / 关键帧 4 秒
     *  - "standard" 标准（默认，中间档）：HEVC 1.5Mbps 或 AVC 2.5Mbps / 关键帧 2 秒
     *  - "fhd" 全高清：HEVC 2.5Mbps 或 AVC 4Mbps / 关键帧 2 秒
     */
    const val QUALITY_SAVER = "saver"
    const val QUALITY_STANDARD = "standard"
    const val QUALITY_FHD = "fhd"

    fun normalizeVideoQuality(q: String?): String =
        if (q == QUALITY_SAVER || q == QUALITY_FHD) q else QUALITY_STANDARD

    fun isVideoQuality(q: String?): Boolean =
        q == QUALITY_SAVER || q == QUALITY_STANDARD || q == QUALITY_FHD

    fun videoQuality(c: Context): String {
        val p = sp(c)
        // 升级到三档画质后首次运行：统一重置为新的「标准」默认档，之后用户手动选择会被记住
        if (!p.getBoolean("video_quality_v2", false)) {
            p.edit().putString("video_quality", QUALITY_STANDARD).putBoolean("video_quality_v2", true).apply()
            return QUALITY_STANDARD
        }
        return normalizeVideoQuality(p.getString("video_quality", QUALITY_STANDARD))
    }

    fun setVideoQuality(c: Context, q: String) {
        sp(c).edit()
            .putString("video_quality", normalizeVideoQuality(q))
            .putBoolean("video_quality_v2", true)
            .apply()
    }

    fun videoQualityLabel(q: String): String = when (q) {
        QUALITY_SAVER -> "省流量"
        QUALITY_FHD -> "全高清"
        else -> "标准"
    }

    /** 上次使用的摄像头：true=前置，false=后置（下次启动/自动续录沿用） */
    fun cameraFront(c: Context): Boolean = sp(c).getBoolean("camera_front", false)
    fun setCameraFront(c: Context, front: Boolean) = sp(c).edit().putBoolean("camera_front", front).apply()

    /** 画面变动片段单独保存开关（默认开启） */
    fun motionEnabled(c: Context): Boolean = sp(c).getBoolean("motion_enabled", true)
    fun setMotionEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean("motion_enabled", on).apply()

    /** 待上报到电脑端的操作记录队列（JSON 数组字符串；电脑端暂时连不上时保留重试） */
    fun opLogPending(c: Context): String = sp(c).getString("oplog_pending", "[]") ?: "[]"
    fun setOpLogPending(c: Context, json: String) = sp(c).edit().putString("oplog_pending", json).apply()

    /** 查看端播放实时/历史音频时是否开启人声增强（自动放大 + 降噪），只影响播放不改存档 */
    fun voiceEnhance(c: Context): Boolean = sp(c).getBoolean("voice_enhance", true)
    fun setVoiceEnhance(c: Context, on: Boolean) = sp(c).edit().putBoolean("voice_enhance", on).apply()

    // ---------- 累计统计（跨重启保留） ----------
    // 旧版本只有视频：stat_segments / stat_uploaded 作为视频计数兜底；新版本视频/音频分开计数
    fun statRecordMs(c: Context): Long = sp(c).getLong("stat_record_ms", 0L)

    fun statVideoSegments(c: Context): Long =
        sp(c).getLong("stat_video_seg", sp(c).getLong("stat_segments", 0L))

    fun statAudioSegments(c: Context): Long = sp(c).getLong("stat_audio_seg", 0L)

    fun statUploadedVideo(c: Context): Long =
        sp(c).getLong("stat_up_video", sp(c).getLong("stat_uploaded", 0L))

    fun statUploadedAudio(c: Context): Long = sp(c).getLong("stat_up_audio", 0L)

    fun statUploadedMotion(c: Context): Long = sp(c).getLong("stat_up_motion", 0L)

    /** 录制时长（每个逻辑分钟只算一次：视频模式看在 mp4 保存、仅音频模式看在 m4a 保存） */
    @Synchronized
    fun addStatRecordMs(c: Context, durMs: Long) {
        val cur = sp(c)
        cur.edit().putLong("stat_record_ms", cur.getLong("stat_record_ms", 0L) + durMs.coerceAtLeast(0)).apply()
    }

    @Synchronized
    fun addStatVideoSegment(c: Context) {
        sp(c).edit().putLong("stat_video_seg", statVideoSegments(c) + 1).apply()
    }

    @Synchronized
    fun addStatAudioSegment(c: Context) {
        sp(c).edit().putLong("stat_audio_seg", statAudioSegments(c) + 1).apply()
    }

    @Synchronized
    fun addStatUploaded(c: Context, audio: Boolean) {
        val cur = sp(c)
        if (audio) {
            cur.edit().putLong("stat_up_audio", statUploadedAudio(c) + 1).apply()
        } else {
            cur.edit().putLong("stat_up_video", statUploadedVideo(c) + 1).apply()
        }
    }

    @Synchronized
    fun addStatUploadedMotion(c: Context) {
        sp(c).edit().putLong("stat_up_motion", statUploadedMotion(c) + 1).apply()
    }

    /** 老版本/重装后一次性从云端回填视频+音频数量（已回填过返回 true） */
    fun statsCloudBackfilled(c: Context): Boolean = sp(c).getBoolean("stats_cloud_backfilled", false)

    /** 变动画面上传数量是否已从云端回填过 */
    fun statsMotionBackfilled(c: Context): Boolean = sp(c).getBoolean("stats_motion_backfilled", false)

    @Synchronized
    fun backfillMotionFromCloud(c: Context, cloudMotion: Long) {
        val cur = maxOf(statUploadedMotion(c), cloudMotion.coerceAtLeast(0))
        sp(c).edit()
            .putLong("stat_up_motion", cur)
            .putBoolean("stats_motion_backfilled", true)
            .apply()
    }

    @Synchronized
    fun backfillStatsFromCloud(c: Context, cloudVideo: Long, cloudAudio: Long, localVideo: Long, localAudio: Long) {
        val cur = sp(c)
        val upV = maxOf(statUploadedVideo(c), cloudVideo.coerceAtLeast(0))
        val upA = maxOf(statUploadedAudio(c), cloudAudio.coerceAtLeast(0))
        val segV = maxOf(statVideoSegments(c), upV + localVideo.coerceAtLeast(0))
        val segA = maxOf(statAudioSegments(c), upA + localAudio.coerceAtLeast(0))
        cur.edit()
            .putLong("stat_up_video", upV)
            .putLong("stat_video_seg", segV)
            .putLong("stat_up_audio", upA)
            .putLong("stat_audio_seg", segA)
            .putBoolean("stats_cloud_backfilled", true)
            .apply()
    }
}
