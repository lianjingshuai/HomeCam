package com.ljs.homecam

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 操作记录页：从电脑端 /operations 拉取所有手机的操作记录（谁在什么时候对哪台手机做了什么） */
class OperationLogActivity : Activity() {
    private lateinit var container: LinearLayout
    private lateinit var txtMsg: TextView
    private lateinit var txtCount: TextView
    private var loading = false
    private var loadGen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_oplog)
        @Suppress("DEPRECATION")
        try {
            window.statusBarColor = Color.WHITE
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        } catch (_: Exception) {
        }
        container = findViewById(R.id.opListContainer)
        txtMsg = findViewById(R.id.txtOpMsg)
        txtCount = findViewById(R.id.txtOpCount)
        findViewById<TextView>(R.id.btnOpBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.btnOpRefresh).setOnClickListener { load() }
    }

    override fun onResume() {
        super.onResume()
        OpLog.flush(this)
        load()
    }

    private fun load() {
        if (loading) return
        val pc = Prefs.pcUrl(this)
        if (pc.isEmpty()) {
            txtMsg.text = "请先在控制页顶部填写电脑端地址"
            txtCount.text = ""
            return
        }
        loading = true
        val gen = ++loadGen
        txtMsg.text = "加载中…"
        Thread({
            var err = ""
            var items: JSONArray? = null
            var total = 0
            var c: HttpURLConnection? = null
            try {
                c = URL(pc.trimEnd('/') + "/operations?limit=300").openConnection() as HttpURLConnection
                c.connectTimeout = 6000
                c.readTimeout = 8000
                val code = c.responseCode
                val body = c.inputStream.bufferedReader().use { it.readText() }
                if (code == 200) {
                    val root = JSONObject(body)
                    items = root.optJSONArray("items")
                    total = root.optInt("total", items?.length() ?: 0)
                } else {
                    err = "电脑端返回 HTTP $code（请确认电脑端已升级到新版）"
                }
            } catch (e: Exception) {
                err = "连接失败: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                try {
                    c?.disconnect()
                } catch (_: Exception) {
                }
            }
            runOnUiThread {
                if (gen != loadGen || isFinishing) return@runOnUiThread
                loading = false
                if (items == null) {
                    txtMsg.text = "$err\n$pc"
                    return@runOnUiThread
                }
                render(items, total)
            }
        }, "hc-oplog-load").start()
    }

    private fun render(items: JSONArray, total: Int) {
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        container.removeAllViews()
        if (items.length() == 0) {
            txtMsg.text = "暂无操作记录"
            txtCount.text = ""
            return
        }
        txtMsg.text = ""
        txtCount.text = "共 $total 条"
        val dark = Color.parseColor("#1A1C1E")
        val gray = Color.parseColor("#8A8F98")
        val body = Color.parseColor("#2B3440")
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val time = o.optString("time", "")
            val actor = o.optString("actor", "").ifEmpty { "未知设备" }
            val target = o.optString("target", "")
            val action = o.optString("action", "")
            val detail = o.optString("detail", "")
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_page_card)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            card.addView(TextView(this).apply {
                text = time
                textSize = 10.5f
                setTextColor(gray)
                setSingleLine(true)
            })
            card.addView(TextView(this).apply {
                text = if (target.isNotEmpty() && target != actor) "$actor  →  $target" else actor
                textSize = 13.5f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(dark)
                setPadding(0, dp(3), 0, 0)
            })
            card.addView(TextView(this).apply {
                text = action + if (detail.isNotEmpty()) "（$detail）" else ""
                textSize = 13f
                setTextColor(body)
                setPadding(0, dp(4), 0, 0)
                setLineSpacing(dp(2).toFloat(), 1f)
            })
            container.addView(
                card,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            )
        }
    }
}
