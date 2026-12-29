package com.ljs.homecam

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 操作记录上报：本机（操作者）对某台手机做了什么操作，统一上报到电脑端 /oplog 记录。
 * 电脑端暂时连不上时先存本地队列，下次操作/回到页面/打开记录页时自动补传。
 */
object OpLog {
    private const val MAX_PENDING = 200
    private val lock = Any()
    @Volatile private var flushing = false

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    fun log(ctx: Context, targetId: String, targetName: String, action: String, detail: String = "") {
        val app = ctx.applicationContext
        try {
            synchronized(lock) {
                val arr = try {
                    JSONArray(Prefs.opLogPending(app))
                } catch (_: Exception) {
                    JSONArray()
                }
                while (arr.length() >= MAX_PENDING) arr.remove(0)
                arr.put(
                    JSONObject()
                        .put("actor", Prefs.deviceName(app))
                        .put("actorId", Prefs.deviceId(app))
                        .put("target", targetName)
                        .put("targetId", targetId)
                        .put("action", action)
                        .put("detail", detail)
                        .put("ts", System.currentTimeMillis())
                )
                Prefs.setOpLogPending(app, arr.toString())
            }
        } catch (_: Exception) {
        }
        flush(app)
    }

    fun flush(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            if (flushing) return
            flushing = true
        }
        Thread({
            try {
                while (true) {
                    val item: JSONObject
                    synchronized(lock) {
                        val arr = try {
                            JSONArray(Prefs.opLogPending(app))
                        } catch (_: Exception) {
                            JSONArray()
                        }
                        if (arr.length() == 0) return@Thread
                        item = arr.getJSONObject(0)
                    }
                    if (!sendOne(app, item)) return@Thread
                    synchronized(lock) {
                        val arr = try {
                            JSONArray(Prefs.opLogPending(app))
                        } catch (_: Exception) {
                            JSONArray()
                        }
                        if (arr.length() > 0) arr.remove(0)
                        Prefs.setOpLogPending(app, arr.toString())
                    }
                }
            } finally {
                synchronized(lock) { flushing = false }
            }
        }, "hc-oplog").start()
    }

    private fun sendOne(ctx: Context, item: JSONObject): Boolean {
        val pc = Prefs.pcUrl(ctx)
        if (pc.isEmpty()) return false
        var c: HttpURLConnection? = null
        try {
            val qs = "actor=" + enc(item.optString("actor")) +
                    "&actorId=" + enc(item.optString("actorId")) +
                    "&target=" + enc(item.optString("target")) +
                    "&targetId=" + enc(item.optString("targetId")) +
                    "&action=" + enc(item.optString("action")) +
                    "&detail=" + enc(item.optString("detail")) +
                    "&ts=" + item.optLong("ts", System.currentTimeMillis())
            c = URL(pc.trimEnd('/') + "/oplog?" + qs).openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.requestMethod = "GET"
            val code = c.responseCode
            try {
                c.inputStream.use { it.readBytes() }
            } catch (_: Exception) {
            }
            return code == 200
        } catch (_: Exception) {
            return false
        } finally {
            try {
                c?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
