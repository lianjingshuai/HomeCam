package com.ljs.homecam

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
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
    companion object {
        /** 前 10 台操作手机固定配色；超过 10 台按黄金角在色相环生成颜色，不会越界或重复崩 */
        private val PALETTE = intArrayOf(
            0xFF2563EB.toInt(), // 蓝
            0xFFC2410C.toInt(), // 橙
            0xFF15803D.toInt(), // 绿
            0xFF7C3AED.toInt(), // 紫
            0xFFBE185D.toInt(), // 玫红
            0xFF0E7490.toInt(), // 青
            0xFFA16207.toInt(), // 赭黄
            0xFFDC2626.toInt(), // 红
            0xFF475569.toInt(), // 灰蓝
            0xFF4D7C0F.toInt()  // 橄榄
        )
        private const val PREF_KEY = "oplog_actor_colors"
    }

    private lateinit var listView: ListView
    private lateinit var txtMsg: TextView
    private lateinit var txtCount: TextView
    private var loading = false
    private var loadGen = 0

    private data class Row(val time: String, val actor: String, val color: Int, val rest: String)

    private class ItemViews(
        val root: LinearLayout,
        val stripeBg: GradientDrawable,
        val pillBg: GradientDrawable,
        val tvTime: TextView,
        val tvActor: TextView,
        val tvRest: TextView
    )

    private val rows = ArrayList<Row>()
    private val actorColorIndex = HashMap<String, Int>()
    private var nextColorIndex = 0
    private val dark = Color.parseColor("#1A1C1E")
    private val bodyColor = Color.parseColor("#2B3440")
    private val gray = Color.parseColor("#8A8F98")
    private val colorPrefs by lazy { getSharedPreferences("homecam", MODE_PRIVATE) }

    private val rowAdapter = object : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val holder: ItemViews
            if (convertView != null && convertView.tag is ItemViews) {
                holder = convertView.tag as ItemViews
            } else {
                val d = resources.displayMetrics.density
                fun dp(v: Int): Int = (v * d).toInt()
                val stripeBg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                }
                val pillBg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(5).toFloat()
                }
                val tvTime = TextView(this@OperationLogActivity).apply {
                    textSize = 9.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(gray)
                    includeFontPadding = false
                    setSingleLine(true)
                }
                // 固定时间列宽（按最长数字模板测量），保证每一行操作者圆角标签左边缘严格对齐
                val timeColWidth = kotlin.math.ceil(tvTime.paint.measureText("88-88 88:88:88")).toInt() + dp(1)
                val tvActor = TextView(this@OperationLogActivity).apply {
                    textSize = 9.5f
                    setTypeface(Typeface.DEFAULT_BOLD)
                    setTextColor(Color.WHITE)
                    includeFontPadding = false
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = dp(104)
                    setPadding(dp(5), dp(1), dp(5), dp(1))
                    background = pillBg
                }
                val tvRest = TextView(this@OperationLogActivity).apply {
                    textSize = 9.5f
                    setTextColor(bodyColor)
                    includeFontPadding = false
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                }
                val stripe = View(this@OperationLogActivity).apply { background = stripeBg }
                val root = LinearLayout(this@OperationLogActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_page_card)
                    setPadding(dp(8), dp(4), dp(9), dp(4))
                }
                root.addView(
                    stripe,
                    LinearLayout.LayoutParams(dp(3), dp(15))
                )
                root.addView(
                    tvTime,
                    LinearLayout.LayoutParams(timeColWidth, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(6)
                    }
                )
                root.addView(
                    tvActor,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(6)
                    }
                )
                root.addView(
                    tvRest,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(5)
                    }
                )
                holder = ItemViews(root, stripeBg, pillBg, tvTime, tvActor, tvRest)
                root.tag = holder
            }
            val row = rows[position]
            holder.stripeBg.setColor(row.color)
            holder.pillBg.setColor(row.color)
            holder.tvTime.text = row.time
            holder.tvActor.text = row.actor
            holder.tvRest.text = row.rest
            return holder.root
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
        loadActorColors()
        listView = findViewById(R.id.opListContainer)
        listView.adapter = rowAdapter
        txtMsg = findViewById(R.id.txtOpMsg)
        txtCount = findViewById(R.id.txtOpCount)
        findViewById<TextView>(R.id.btnOpRefresh).setOnClickListener { load() }
    }

    override fun onResume() {
        super.onResume()
        OpLog.flush(this)
        load()
    }

    private fun loadActorColors() {
        try {
            val j = JSONObject(colorPrefs.getString(PREF_KEY, "{}") ?: "{}")
            val keys = j.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val idx = j.optInt(k, -1)
                if (idx >= 0 && k.isNotEmpty()) {
                    actorColorIndex[k] = idx
                    if (idx >= nextColorIndex) nextColorIndex = idx + 1
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun persistActorColors() {
        try {
            val j = JSONObject()
            for ((k, v) in actorColorIndex) j.put(k, v)
            colorPrefs.edit().putString(PREF_KEY, j.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun colorForIndex(index: Int): Int {
        if (index in PALETTE.indices) return PALETTE[index]
        // 超过 10 台手机：用黄金角在色相环生成稳定颜色，index 任意大也不会越界
        val n = index - PALETTE.size
        val hue = (20f + n * 137.508f) % 360f
        return Color.HSVToColor(floatArrayOf(hue, 0.68f, 0.68f))
    }

    private fun actorColor(key: String): Int {
        actorColorIndex[key]?.let { return colorForIndex(it) }
        val idx = nextColorIndex++
        actorColorIndex[key] = idx
        persistActorColors()
        return colorForIndex(idx)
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

    private fun buildRest(actor: String, target: String, action: String, detail: String): String {
        val act = action + if (detail.isNotEmpty()) "（$detail）" else ""
        val parts = ArrayList<String>(2)
        if (target.isNotEmpty() && target != actor) parts.add("→ $target")
        if (act.isNotEmpty()) parts.add(act)
        return parts.joinToString(" · ")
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
            val actorKey = o.optString("actorId", "").ifEmpty { actor }
            rows.add(Row(time, actor, actorColor(actorKey), buildRest(actor, target, action, detail)))
        }
        txtMsg.visibility = View.GONE
        txtCount.text = "共 $total 条"
        rowAdapter.notifyDataSetChanged()
        listView.setSelection(0)
    }
}
