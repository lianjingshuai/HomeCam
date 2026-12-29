package com.ljs.homecam.viewer

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.ljs.homecam.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 缓存列表：base 为录制端（手机本地缓存）或台式机电脑端（某台手机的缓存）。
 * 顶部可切换「视频缓存 / 音频缓存」；支持播放；支持「多选」后批量下载到手机“下载/HomeCam”文件夹。
 */
class FilesActivity : Activity() {
    private var baseUrl = ""
    private var device = ""
    private lateinit var adapter: FileAdapter
    private lateinit var txtMsg: TextView
    private lateinit var btnSelect: TextView
    private lateinit var btnDownload: TextView
    private lateinit var btnRefresh: TextView
    private lateinit var tabVideo: TextView
    private lateinit var tabMotion: TextView
    private lateinit var tabAudio: TextView
    private val names = ArrayList<String>()
    private val items = ArrayList<JSONObject>()
    private var mediaType = "video"
    private var loadGen = 0

    private val pageSize = 100
    private var totalCount = 0
    private var loading = false
    private var hasMore = false
    private var selectMode = false
    private val selected = HashSet<String>()
    private val downloaded = HashSet<String>()
    private val downloading = HashSet<String>()
    private var downloadingActive = false
    private var pendingDownloadNames: List<String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_files)
        val title = intent.getStringExtra("title") ?: "历史录像"
        baseUrl = (intent.getStringExtra("base") ?: "").trimEnd('/')
        device = intent.getStringExtra("device") ?: ""
        findViewById<TextView>(R.id.txtTitle).text = title
        txtMsg = findViewById(R.id.txtMsg)
        btnSelect = findViewById(R.id.btnSelect)
        btnDownload = findViewById(R.id.btnDownload)
        btnRefresh = findViewById(R.id.btnRefresh)
        tabVideo = findViewById(R.id.tabVideo)
        tabMotion = findViewById(R.id.tabMotion)
        tabAudio = findViewById(R.id.tabAudio)
        tabVideo.setOnClickListener { switchType("video") }
        tabMotion.setOnClickListener { switchType("motion") }
        tabAudio.setOnClickListener { switchType("audio") }
        updateTabs()
        val list = findViewById<ListView>(R.id.listFiles)
        adapter = FileAdapter()
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            if (pos !in items.indices) return@setOnItemClickListener
            if (selectMode) {
                toggleSelected(items[pos].optString("name"))
            } else {
                val n = items[pos].optString("name")
                startActivity(
                    Intent(this, PlayerActivity::class.java)
                        .putExtra("url", fileUrl(n))
                        .putExtra("title", n)
                        .putExtra("type", mediaType)
                )
            }
        }
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}
            override fun onScroll(view: AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) {
                if (!loading && hasMore && totalItemCount > 0 && firstVisibleItem + visibleItemCount >= totalItemCount - 5) {
                    fetchPage(false)
                }
            }
        })
        list.setOnItemLongClickListener { _, _, pos, _ ->
            if (!selectMode) {
                selectMode = true
                selected.clear()
            }
            if (pos in items.indices) toggleSelected(items[pos].optString("name"))
            adapter.notifyDataSetChanged()
            updateButtons()
            true
        }
        btnSelect.setOnClickListener {
            selectMode = !selectMode
            if (!selectMode) selected.clear()
            adapter.notifyDataSetChanged()
            updateButtons()
        }
        btnDownload.setOnClickListener { startBatchDownload() }
        btnRefresh.setOnClickListener { load() }
        updateButtons()
        load()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1002) {
            val pend = pendingDownloadNames
            pendingDownloadNames = null
            if (pend != null) {
                if (Build.VERSION.SDK_INT >= 29 ||
                    checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                ) {
                    doDownload(pend)
                } else {
                    Toast.makeText(this, "需要存储权限才能下载到「下载」文件夹", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun switchType(type: String) {
        if (downloadingActive || mediaType == type) return
        mediaType = type
        selectMode = false
        selected.clear()
        updateTabs()
        updateButtons()
        load()
    }

    private fun updateTabs() {
        fun style(tv: TextView, on: Boolean) {
            if (on) {
                tv.setBackgroundResource(R.drawable.bg_tab_on_dark)
                tv.setTextColor(Color.parseColor("#FFFFFF"))
                tv.setTypeface(tv.typeface, Typeface.BOLD)
            } else {
                tv.background = null
                tv.setTextColor(Color.parseColor("#9AA6B2"))
                tv.setTypeface(tv.typeface, Typeface.NORMAL)
            }
        }
        style(tabVideo, mediaType == "video")
        style(tabMotion, mediaType == "motion")
        style(tabAudio, mediaType == "audio")
    }

    private fun typeLabel(): String = when (mediaType) {
        "audio" -> "音频"
        "motion" -> "变动画面"
        else -> "视频"
    }

    private fun fileUrl(n: String): String {
        val devQ = if (device.isNotEmpty()) "&device=" + URLEncoder.encode(device, "UTF-8") else ""
        return "$baseUrl/file?name=" + URLEncoder.encode(n, "UTF-8") + devQ + "&type=$mediaType"
    }

    private fun toggleSelected(name: String) {
        if (name.isEmpty()) return
        if (!selected.add(name)) selected.remove(name)
        adapter.notifyDataSetChanged()
        updateButtons()
    }

    private fun updateButtons() {
        btnSelect.text = if (selectMode) "取消多选" else "多选"
        btnDownload.visibility = if (selectMode) View.VISIBLE else View.GONE
        btnDownload.text = "下载所选(${selected.size})"
        btnDownload.isEnabled = selectMode && selected.isNotEmpty() && !downloadingActive
        btnRefresh.isEnabled = !downloadingActive
        btnSelect.isEnabled = !downloadingActive
        btnDownload.alpha = if (btnDownload.isEnabled) 1f else 0.4f
        btnSelect.alpha = if (downloadingActive) 0.4f else 1f
        btnRefresh.alpha = if (downloadingActive) 0.4f else 1f
        tabVideo.isEnabled = !downloadingActive
        tabMotion.isEnabled = !downloadingActive
        tabAudio.isEnabled = !downloadingActive
        tabVideo.alpha = if (downloadingActive) 0.5f else 1f
        tabMotion.alpha = if (downloadingActive) 0.5f else 1f
        tabAudio.alpha = if (downloadingActive) 0.5f else 1f
    }

    private fun load() {
        if (downloadingActive) return
        if (baseUrl.isEmpty()) {
            txtMsg.text = "未指定服务器地址（该设备未上报 IP 或电脑端未配置）"
            return
        }
        loadGen++
        loading = false
        hasMore = false
        totalCount = 0
        names.clear()
        items.clear()
        selected.clear()
        adapter.notifyDataSetChanged()
        updateButtons()
        fetchPage(true)
    }

    /** 分页加载：先加载最新的一页（100 条），滑到底再加载下一页 */
    private fun fetchPage(reset: Boolean) {
        if (loading) return
        loading = true
        val gen = loadGen
        val type = mediaType
        val offset = if (reset) 0 else items.size
        val typeName = when (type) {
            "audio" -> "音频"
            "motion" -> "变动画面"
            else -> "视频"
        }
        txtMsg.text = if (reset) "加载中… $baseUrl" + (if (device.isNotEmpty()) " / $device" else "") else "加载更多…"
        Thread {
            try {
                val qs = ArrayList<String>()
                if (device.isNotEmpty()) qs.add("device=" + URLEncoder.encode(device, "UTF-8"))
                qs.add("type=$type")
                qs.add("offset=$offset")
                qs.add("limit=$pageSize")
                val c = URL("$baseUrl/files?" + qs.joinToString("&")).openConnection() as HttpURLConnection
                c.connectTimeout = 10000
                c.readTimeout = 20000
                val code = c.responseCode
                val body = c.inputStream.bufferedReader().use { it.readText() }
                val totalHdr = c.getHeaderField("X-Total-Count")?.toIntOrNull() ?: -1
                if (code != 200) {
                    runOnUiThread {
                        if (gen != loadGen || isFinishing) return@runOnUiThread
                        loading = false
                        txtMsg.text = "服务器返回 HTTP $code"
                    }
                    return@Thread
                }
                val arr = JSONArray(body)
                val newItems = ArrayList<JSONObject>(arr.length())
                for (i in 0 until arr.length()) newItems.add(arr.getJSONObject(i))
                runOnUiThread {
                    if (gen != loadGen) return@runOnUiThread
                    if (isFinishing) return@runOnUiThread
                    if (reset) {
                        items.clear()
                        names.clear()
                        selected.clear()
                    }
                    for (o in newItems) {
                        items.add(o)
                        names.add(o.optString("name"))
                    }
                    loading = false
                    totalCount = if (totalHdr >= 0) totalHdr else items.size
                    hasMore = items.size < totalCount
                    adapter.notifyDataSetChanged()
                    updateButtons()
                    txtMsg.text = when {
                        names.isEmpty() -> "暂无${typeName}缓存（$baseUrl）"
                        hasMore -> "共 $totalCount 个 · 已加载 ${names.size} 个（滑到底继续加载）· 点击播放 / 多选批量下载"
                        else -> "共 $totalCount 个 · 点击播放 / 长按或多选后批量下载"
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (gen != loadGen || isFinishing) return@runOnUiThread
                    loading = false
                    txtMsg.text = "连接失败: ${e.message}\n$baseUrl"
                }
            }
        }.start()
    }

    // ---------------- 批量下载 ----------------

    private fun startBatchDownload() {
        if (downloadingActive) return
        val toDownload = ArrayList<String>()
        for (o in items) {
            val n = o.optString("name")
            if (selected.contains(n)) toDownload.add(n)
        }
        if (toDownload.isEmpty()) return
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadNames = toDownload
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1002)
            return
        }
        doDownload(toDownload)
    }

    private fun doDownload(namesToGet: List<String>) {
        if (downloadingActive) return
        downloadingActive = true
        val total = namesToGet.size
        val okCount = AtomicInteger(0)
        val failCount = AtomicInteger(0)
        val finished = AtomicInteger(0)
        for (n in namesToGet) downloading.add(n)
        adapter.notifyDataSetChanged()
        updateButtons()
        txtMsg.text = "开始下载 $total 个文件到「${saveLabel()}」…"
        val pool = Executors.newFixedThreadPool(2)
        for (n in namesToGet) {
            pool.execute {
                var lastPct = -1
                val ok = downloadOne(n) { pct ->
                    if (pct != lastPct) {
                        lastPct = pct
                        runOnUiThread {
                            if (!isFinishing) {
                                txtMsg.text = "正在下载 ${finished.get() + 1}/$total：$n  $pct%"
                            }
                        }
                    }
                }
                runOnUiThread {
                    downloading.remove(n)
                    if (ok) {
                        downloaded.add(n)
                        okCount.incrementAndGet()
                    } else {
                        failCount.incrementAndGet()
                    }
                    finished.incrementAndGet()
                    adapter.notifyDataSetChanged()
                    txtMsg.text = "正在下载 ${minOf(finished.get() + 1, total)}/$total …（已成功 ${okCount.get()}）"
                }
            }
        }
        Thread {
            pool.shutdown()
            try {
                pool.awaitTermination(60, TimeUnit.MINUTES)
            } catch (_: InterruptedException) {
            }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                downloadingActive = false
                updateButtons()
                txtMsg.text = "下载完成：成功 ${okCount.get()} 个，失败 ${failCount.get()} 个 · 保存在「${saveLabel()}」"
                if (failCount.get() == 0) {
                    Toast.makeText(this, "已下载 ${okCount.get()} 个到「${saveLabel()}」", Toast.LENGTH_LONG).show()
                    selectMode = false
                    selected.clear()
                    adapter.notifyDataSetChanged()
                    updateButtons()
                }
            }
        }.start()
    }

    private fun saveLabel(): String = "下载/HomeCam"

    /** 下载单个文件：API29+ 写 MediaStore 公共下载目录（无需权限）；旧系统写外部存储 Download/HomeCam（需权限） */
    private fun downloadOne(name: String, onProgress: (Int) -> Unit): Boolean {
        var conn: HttpURLConnection? = null
        var out: OutputStream? = null
        var uri: Uri? = null
        try {
            val c = URL(fileUrl(name)).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = 10000
            c.readTimeout = 30000
            if (c.responseCode != 200) return false
            val total = c.contentLengthLong
            val displayName = (if (device.isNotEmpty()) device + "_" else "") + name
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, if (mediaType == "audio") "audio/mp4" else "video/mp4")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HomeCam")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                out = contentResolver.openOutputStream(uri!!) ?: return false
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "HomeCam")
                dir.mkdirs()
                out = FileOutputStream(File(dir, displayName))
            }
            val input = c.inputStream
            val buf = ByteArray(64 * 1024)
            var written = 0L
            var lastPct = -1
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                written += n
                if (total > 0) {
                    val pct = (written * 100 / total).toInt()
                    if (pct >= lastPct + 10 || pct == 100) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
            }
            out.flush()
            out.close()
            out = null
            if (Build.VERSION.SDK_INT >= 29 && uri != null) {
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                contentResolver.update(uri!!, done, null, null)
            }
            return true
        } catch (_: Exception) {
            try {
                out?.close()
            } catch (_: Exception) {
            }
            if (uri != null) {
                try {
                    contentResolver.delete(uri!!, null, null)
                } catch (_: Exception) {
                }
            }
            return false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- 列表适配器 ----------------

    private inner class FileAdapter : BaseAdapter() {
        private val d = resources.displayMetrics.density
        private val timeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

        private inner class Holder(val chk: CheckBox, val name: TextView, val meta: TextView)

        private fun dp(v: Int): Int = (v * d).toInt()

        override fun getCount(): Int = names.size
        override fun getItem(position: Int): Any = names[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val outer: LinearLayout
            val h: Holder
            if (convertView is LinearLayout && convertView.tag is Holder) {
                outer = convertView
                h = outer.tag as Holder
            } else {
                outer = LinearLayout(this@FilesActivity)
                outer.orientation = LinearLayout.VERTICAL
                outer.setPadding(0, 0, 0, dp(8))

                val card = LinearLayout(this@FilesActivity)
                card.orientation = LinearLayout.HORIZONTAL
                card.gravity = Gravity.CENTER_VERTICAL
                card.setBackgroundResource(R.drawable.bg_list_card)
                card.setPadding(dp(12), dp(11), dp(12), dp(11))

                val chk = CheckBox(this@FilesActivity)
                chk.isFocusable = false
                chk.isClickable = false
                chk.minHeight = 0
                chk.minWidth = 0
                chk.setPadding(0, 0, 0, 0)
                chk.setButtonDrawable(R.drawable.cb_selector)
                val chkLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
                chkLp.marginEnd = dp(8)
                card.addView(chk, chkLp)

                val col = LinearLayout(this@FilesActivity)
                col.orientation = LinearLayout.VERTICAL
                val name = TextView(this@FilesActivity)
                name.setTextColor(0xFFFFFFFF.toInt())
                name.textSize = 14f
                name.typeface = Typeface.DEFAULT_BOLD
                name.includeFontPadding = false
                name.maxLines = 1
                name.ellipsize = TextUtils.TruncateAt.MIDDLE
                col.addView(name, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))
                val meta = TextView(this@FilesActivity)
                meta.setTextColor(0xFF9AA6B2.toInt())
                meta.textSize = 11.5f
                meta.includeFontPadding = false
                meta.maxLines = 1
                meta.ellipsize = TextUtils.TruncateAt.END
                meta.setPadding(0, dp(4), 0, 0)
                col.addView(meta, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))
                card.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                outer.addView(card, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ))

                h = Holder(chk, name, meta)
                outer.tag = h
            }

            val o = items[position]
            val n = o.optString("name")
            val size = fmtSize(o.optLong("size"))
            val mt = o.optLong("mtime", 0L)
            val timeStr = if (mt > 0) timeFmt.format(Date(mt * 1000L)) else ""
            var suffix = ""
            var metaColor = 0xFF9AA6B2.toInt()
            if (downloaded.contains(n)) {
                suffix = " · ✓ 已下载"
                metaColor = 0xFF4CD07D.toInt()
            } else if (downloading.contains(n)) {
                suffix = " · ↓ 下载中…"
                metaColor = 0xFF6CC0FF.toInt()
            }
            h.name.text = n
            h.meta.text = (if (timeStr.isEmpty()) size else "$size · $timeStr") + suffix
            h.meta.setTextColor(metaColor)
            h.chk.visibility = if (selectMode) View.VISIBLE else View.GONE
            h.chk.isChecked = selected.contains(n)
            return outer
        }
    }

    private fun fmtSize(b: Long): String {
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", b / 1024.0 / 1024.0 / 1024.0)
            b >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", b / 1024.0 / 1024.0)
            else -> "${b / 1024} KB"
        }
    }
}
