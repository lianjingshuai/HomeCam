package com.ljs.homecam

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 手机列表：动态来自电脑端 GET /devices（不再写死）。
 * 每台手机 = 名称 + Tailscale IP + 端口 + 电脑端录像子文件夹名 + 在线状态。
 */
object Devices {
    data class Dev(
        val folder: String,
        val name: String,
        val ip: String,
        val port: Int,
        val client: String,
        val online: Boolean,
        val videoCount: Long,
        val audioCount: Long,
        val lastSeen: Long,
        val isSelf: Boolean = false
    ) {
        /** 录制端地址；没有上报 IP（如旧的未登记文件夹）时为 null */
        val camUrl: String? get() = if (ip.isNotEmpty()) "http://$ip:$port" else null
    }

    fun parse(json: String, selfClient: String): List<Dev> {
        val out = ArrayList<Dev>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val folder = o.optString("folder", "")
                if (folder.isEmpty()) continue
                val client = o.optString("client", "")
                val port = o.optInt("port", Prefs.PORT).let { if (it in 1..65535) it else Prefs.PORT }
                out.add(
                    Dev(
                        folder = folder,
                        name = o.optString("name", folder).ifEmpty { folder },
                        ip = o.optString("ip", ""),
                        port = port,
                        client = client,
                        online = o.optBoolean("online", false),
                        videoCount = o.optLong("videos", 0L),
                        audioCount = o.optLong("audios", 0L),
                        lastSeen = o.optLong("lastSeen", 0L),
                        isSelf = selfClient.isNotEmpty() && client == selfClient
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 从电脑端拉取设备列表原始 JSON；失败返回 null */
    fun fetchRaw(pcUrl: String): String? {
        if (pcUrl.isEmpty()) return null
        var c: HttpURLConnection? = null
        return try {
            c = URL(pcUrl.trimEnd('/') + "/devices").openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 6000
            val code = c.responseCode
            val body = c.inputStream.bufferedReader().use { it.readText() }
            if (code == 200) body else null
        } catch (_: Exception) {
            null
        } finally {
            try {
                c?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /** 从电脑端拉取设备列表；失败返回 null */
    fun fetch(pcUrl: String, selfClient: String): List<Dev>? {
        val raw = fetchRaw(pcUrl) ?: return null
        return parse(raw, selfClient)
    }

    /** 本机合成条目：电脑端连不上 / 列表里还没有自己时也能显示本机卡片 */
    fun selfDevice(ctx: Context): Dev {
        val ip = NetInfo.tailscaleIp() ?: ""
        return Dev(
            folder = Prefs.uploadFolder(ctx),
            name = Prefs.deviceName(ctx),
            ip = ip,
            port = Prefs.PORT,
            client = Prefs.deviceId(ctx),
            online = ip.isNotEmpty(),
            videoCount = 0L,
            audioCount = 0L,
            lastSeen = System.currentTimeMillis() / 1000L,
            isSelf = true
        )
    }

    /** 把本机条目合并进列表：本机永远排第一，后面是其他手机（本机实时 IP 补齐并标记 isSelf） */
    fun withSelf(ctx: Context, list: List<Dev>): List<Dev> {
        val self = selfDevice(ctx)
        var selfEntry: Dev? = null
        val others = ArrayList<Dev>(list.size + 1)
        for (d in list) {
            val same = d.folder == self.folder || (self.client.isNotEmpty() && d.client == self.client)
            if (same) {
                if (selfEntry == null) {
                    val ip = if (d.ip.isNotEmpty()) d.ip else self.ip
                    selfEntry = d.copy(ip = ip, isSelf = true)
                }
            } else {
                others.add(d)
            }
        }
        val out = ArrayList<Dev>(others.size + 1)
        out.add(selfEntry ?: self)
        out.addAll(others)
        return out
    }
}
