package com.ljs.homecam

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 操作记录页：从电脑端 /operations 拉取所有手机的操作记录（谁在什么时候对哪台手机做了什么） */
class OperationLogActivity : Activity() {
    private lateinit var listView: ListView
    private lateinit var txtMsg: TextView
    private lateinit var txtCount: TextView
    private var loading = false
    private var loadGen = 0

    private data class Row(val time: String, val body: CharSequence)

    private val rows = ArrayList<Row>()
    private val dark = Color.parseColor("#1A1C1E")
    private val bodyColor = Color.parseColor("#2B3440")
    private val gray = Color.parseColor("#8A8F98")

    private val rowAdapter = object : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val d = resources.displayMetrics.density
            fun dp(v: Int): Int = (v * d).toInt()
            val root: LinearLayout
            val tvTime: TextView
            val tvBody: TextView
            if (convertView is LinearLayout && convertView.tag is Array<*>) {
                root = convertView
                val tag = convertView.tag as Array<*>
                tvTime = tag[0] as TextView
                tvBody = tag[1] as TextView
            } else {
                root = LinearLayout(this@OperationLogActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_page_card)
                    setPadding(dp(9), dp(4), dp(9), dp(4))
                }
                tvTime = TextView(this@OperationLogActivity).apply {
                    textSize = 9.5f
                    setTextColor(gray)
                    includeFontPadding = false
                    setSingleLine(true)
                }
                tvBody = TextView(this@OperationLogActivity).apply {
                    textSize = 12f
                    setTextColor(dark)
                    includeFontPadding = false
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                }
                root.addView(tvTime, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                root.addView(
                    tvBody,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(7)
                    }
                )
                root.tag = arrayOf(tvTime, tvBody)
            }
            val row = rows[position]
            tvTime.text = row.time
            tvBody.text = row.body
            return root
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_oplog)
        @Suppress("DEPRECATION")
        try {
            window.statusBarColor = Color.WHITE
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        } catch (_: Exception) {
        }
        listView = findViewById(R.id.opListContainer)
        listView.adapter = rowAdapter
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
            txtMsg.visibility = View.VISIBLE
            txtMsg.text = "请先在控制页顶部填写电脑端地址"
            txtCount.text = ""
            return
        }
        loading = true
        val gen = ++loadGen
        txtMsg.visibility = View.VISIBLE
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
                    txtMsg.visibility = View.VISIBLE
                    txtMsg.text = "$err\n$pc"
                    return@runOnUiThread
                }
                render(items, total)
            }
        }, "hc-oplog-load").start()
    }

    private fun shortTime(time: String): String {
        val s = time.trim()
        // 2026-12-29 20:50:12 → 12-29 20:50:12，省出空间给操作者/目标/动作同一行显示
        return if (s.length >= 19 && s[4] == '-' && s[7] == '-' && s[10] == ' ') s.substring(5) else s
    }

    private fun buildBody(actor: String, target: String, action: String, detail: String): CharSequence {
        val who = if (target.isNotEmpty() && target != actor) "$actor  →  $target" else actor
        val act = action + if (detail.isNotEmpty()) "（$detail）" else ""
        val sb = SpannableStringBuilder(who)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, who.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (act.isNotEmpty()) {
            sb.append(" · ")
            val start = sb.length
            sb.append(act)
            sb.setSpan(ForegroundColorSpan(bodyColor), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun render(items: JSONArray, total: Int) {
        rows.clear()
        if (items.length() == 0) {
            rowAdapter.notifyDataSetChanged()
            txtMsg.visibility = View.VISIBLE
            txtMsg.text = "暂无操作记录"
            txtCount.text = ""
            return
        }
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val time = shortTime(o.optString("time", ""))
            val actor = o.optString("actor", "").ifEmpty { "未知设备" }
            val target = o.optString("target", "")
            val action = o.optString("action", "")
            val detail = o.optString("detail", "")
            rows.add(Row(time, buildBody(actor, target, action, detail)))
        }
        txtMsg.visibility = View.GONE
        txtCount.text = "共 $total 条"
        rowAdapter.notifyDataSetChanged()
        listView.setSelection(0)
    }
}
