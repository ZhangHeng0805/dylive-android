package cn.zhangheng.livemonitor.core

import android.os.Build
import android.util.Log
import cn.zhangheng.livemonitor.App
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * 使用情况上报：安卓端把设备与使用事件回传 PC 端同一条埋点接口（`POST /client-info`）。
 *
 * 三个设计约束，都是踩过的坑：
 *
 * 1. **接口地址不写死**。PC 端挂在 cpolar 隧道后面，域名重启就换，所以只认 GitHub Pages 上那份
 *    `config.json` 的 `redirectUrl`，拉下来缓存 6 小时；隧道换了、配置更新了，App 自己跟上，
 *    不需要重装。拉不到就沿用上一次缓存，连缓存都没有就静静放弃，不打扰用户。
 *
 * 2. **请求体沿用网页埋点的老字段名**（`client.dt/dl/br/os/sr` …）。PC 端 `ClientHandler` 只认这组键，
 *    `cid` 当访客 ID、`dt` 当页面标题、`dl` 当页面地址；换别的键名，整条会落到日志的 `raw` 字段里，
 *    可视化页面直接看不见。
 *
 * 3. **失败不重试轰炸**。事件先进本地队列（最多 [MAX_QUEUE] 条），下一次上报时顺手补发；
 *    PC 端没开机、隧道断了都算正常情况，超时就丢在队列里，绝不阻塞界面与录制。
 */
object UsageReporter {

    /**
     * 配置源，按顺序试，谁先通就用谁。
     *
     * 实测（2026-12-25，家宽出厂网络）：GitHub Pages 时通时不通，`raw.githubusercontent.com`
     * 与 `cdn.jsdelivr.net` 直接握手失败，`gcore.jsdelivr.net` 稳定 200。所以 Pages 只当"最权威的备选"，
     * 镜像排前面一点，实际顺序还会把「上次成功那个」提到最前（见 [ensureBase]）。
     */
    private val CONFIG_SOURCES = arrayOf(
        "https://zhangheng0805.github.io/LiveMonitoringRecordingPage/redirect/json/config.json",
        "https://gcore.jsdelivr.net/gh/ZhangHeng0805/LiveMonitoringRecordingPage@main/redirect/json/config.json",
        "https://cdn.jsdelivr.net/gh/ZhangHeng0805/LiveMonitoringRecordingPage@main/redirect/json/config.json"
    )

    /** PC 端埋点接口路径，前面拼 config.json 里的 redirectUrl */
    private const val API_PATH = "/client-info"

    /** IP 归属地查询（和网页 `client-info.js` 同一个接口），必须带 config.json 里的 ticket */
    private const val IP_URL = "https://my.ip.cn/json/"

    /** 归属地缓存 10 分钟，和网页埋点同口径：切网换出口后最多晚 10 分钟纠正 */
    private const val IP_TTL = 10 * 60 * 1000L

    /** 本地待发队列上限：再多也没意义，久了只会攒一堆过期事件 */
    private const val MAX_QUEUE = 30

    /** config.json 缓存时间：隧道地址不会频繁变，6 小时拉一次足够 */
    private const val CONFIG_TTL = 6 * 60 * 60 * 1000L

    /** 事件种类，path 进 `dl`（报表里当页面地址），label 进 `dt`（报表里当标题） */
    enum class Kind(val path: String, val label: String) {
        LAUNCH("launch", "启动"),
        MONITOR_START("monitor-start", "开始监听"),
        TEST("test", "手动测试");
    }

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "usage-report").apply { isDaemon = true }
    }

    /** 每个进程只报一次「启动」，Activity 重建/转屏不重复 */
    private val bootOnce = AtomicBoolean(false)

    /**
     * 超时压到 4 秒：配置源最多三个，最坏情况也就是十几秒的后台等待；
     * 上报本身走隧道通常 1 秒内就回，等太久只会在后台线程里干耗。
     */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val queueFile: File by lazy { File(App.ctx().filesDir, "stat-queue.json") }

    private val clock by lazy { SimpleDateFormat("HH:mm:ss", Locale.CHINA) }

    // ------------------------------------------------------------ 对外入口

    /** App 启动：拉一次接口地址 + 报一条「启动」 */
    fun onProcessStart() {
        if (!bootOnce.compareAndSet(false, true)) return
        if (!Prefs.statEnabled) return
        submit {
            ensureBase(false)
            send(Kind.LAUNCH, "")
        }
    }

    /**
     * 开始监听：调用方等首轮接口回来后再调，把接口刚拿到的昵称传进来（[nickHint]）。
     * 昵称优先取接口的，其次取本地缓存的房间信息，都没有才退化成房间号；
     * 房间号另外拼进 `dl`，报表里点开地址就能对上是哪个直播间。
     * 只在监听真正跑起来时发这一条，停止、录制都不再上报。
     */
    fun monitorStart(rid: String, nickHint: String = "") {
        val id = rid.trim()
        val nick = nickHint.trim().ifBlank { if (id.isBlank()) "" else Prefs.cachedNick(id) }
        val detail = when {
            nick.isNotBlank() -> nick
            id.isNotBlank() -> RoomId.display(id)
            else -> ""
        }
        // 上报路径里只放纯房间号（哔哩哔哩另带 platform 标记），别把内部的 `bili:` 前缀带到报表上
        val query = when {
            id.isBlank() -> ""
            RoomId.platform(id) == LivePlatform.BILIBILI ->
                "?rid=${RoomId.raw(id)}&platform=bilibili"

            else -> "?rid=${RoomId.raw(id)}"
        }
        submit {
            ensureBase(false)
            send(Kind.MONITOR_START, detail, query)
        }
    }

    /** 设置页「立即上报一次」：马上跑一条测试事件，结果回主线程 */
    fun test(reply: (String) -> Unit) {
        submit {
            if (!Prefs.statEnabled) {
                reply("上报已关闭")
                return@submit
            }
            ensureBase(false)
            if (Prefs.statBase.isBlank()) {
                reply("还没拿到接口地址，检查网络后重试")
                return@submit
            }
            appendToQueue(bodyOf(Kind.TEST, ""))
            val ok = flush()
            reply(if (ok) "已上报，可到 PC 端报表查看" else Prefs.statLastResult.ifBlank { "上报失败" })
        }
    }

    /** 设置页「重新获取接口地址」：忽略 6 小时缓存，强制再拉一次 config.json */
    fun refreshBase(reply: (String) -> Unit) {
        submit {
            ensureBase(true)
            val b = Prefs.statBase
            reply(if (b.isBlank()) "获取失败，请检查网络" else "已更新：$b")
        }
    }

    /** 当前接口根地址，给设置页展示 */
    fun base(): String = Prefs.statBase

    // ------------------------------------------------------------ 内部实现

    private fun submit(block: () -> Unit) {
        if (!Prefs.statEnabled) return
        quietly { io.execute(block) }
    }

    /** 保证 `Prefs.statBase` 是新鲜可用的：手动填了就直接用，否则按源顺序拉 config.json */
    private fun ensureBase(force: Boolean) {
        // 手动地址优先级最高：CDN 全断、隧道又刚换域名时，这里还能救回来
        val manual = Prefs.statManual.trim().trimEnd('/')
        if (manual.startsWith("http://") || manual.startsWith("https://")) {
            if (Prefs.statBase != manual) {
                Prefs.statBase = manual
                Prefs.statBaseAt = System.currentTimeMillis()
            }
            return
        }
        val cached = Prefs.statBase
        val fresh = System.currentTimeMillis() - Prefs.statBaseAt < CONFIG_TTL
        if (!force && cached.isNotBlank() && fresh) return

        // 上次成功的源提到最前：国内网络下 GitHub Pages 经常要等满超时，别每次都先白等一遍
        val last = Prefs.statSrc
        val order = buildList {
            if (last in CONFIG_SOURCES.indices) add(last)
            CONFIG_SOURCES.indices.forEach { if (it != last) add(it) }
        }
        for (idx in order) {
            val cfg = fetchConfig(CONFIG_SOURCES[idx]) ?: continue
            val base = cfg.optString("redirectUrl").trim().trimEnd('/')
            if (base.startsWith("https://") || base.startsWith("http://")) {
                Prefs.statBase = base
                Prefs.statBaseAt = System.currentTimeMillis()
                Prefs.statSrc = idx
                // 顺手把查归属地要用的 ticket 一起存下来，省一次请求
                cfg.optJSONObject("ip")?.optString("ticket")?.takeIf { it.isNotBlank() }?.let {
                    Prefs.statTicket = it
                }
                Log.i(TAG, "接口地址（源 $idx）：$base$API_PATH")
                return
            }
        }
        Log.i(TAG, "所有配置源都失败，沿用缓存：${Prefs.statBase.ifBlank { "无" }}")
    }

    /** 拉一个配置源，解析成 JSON；连不上/内容不对都回 null，交给下一个源 */
    private fun fetchConfig(url: String): JSONObject? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", ua()).build()
        client.newCall(req).execute().use { r ->
            if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()) else null
        }
    }.getOrElse {
        Log.i(TAG, "配置源失败：${url.substringAfter("://").substringBefore("/")}（${it.message}）")
        null
    }

    private fun send(kind: Kind, detail: String, query: String = "") {
        if (!Prefs.statEnabled) return
        appendToQueue(bodyOf(kind, detail, query))
        flush()
    }

    /** 按 PC 端 `client-info` 认的老字段名组装请求体 */
    private fun bodyOf(kind: Kind, detail: String, query: String = ""): String {
        val ctx = App.ctx()
        val dm = ctx.resources.displayMetrics
        val title = (kind.label + if (detail.isBlank()) "" else " · $detail").take(200)
        val c = JSONObject()
            .put("cid", installId())
            .put("dt", title)
            .put("dl", "android://${kind.path}$query")
            .put("os", "Android")
            .put("osv", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            .put("bs", APP_LABEL)
            .put("bsv", versionName())
            .put("ul", Locale.getDefault().toString())
            .put("sr", "${dm.widthPixels}x${dm.heightPixels}")
            .put("br", deviceName())
            .put("app", "android")
            .put("r", System.currentTimeMillis())
        val root = JSONObject().put("client", c)
        // IP 归属地单独放一个 ip 对象，PC 端把 country/province/city/district 拼成 geo、isp 单列；
        // 查不到就不带，这条记录照样入库，只是地区为空
        ipBlock()?.let { root.put("ip", it) }
        return root.toString()
    }

    /**
     * 公网 IP + 归属地，字段名与网页 `client-info.js` 完全一致（ip/country/province/city/district/isp）。
     *
     * 网页是 `fetch('https://my.ip.cn/json/?ticket=…')`，ticket 来自 `window.xxxr.ip.ticket`，
     * 也就是 config.json 里的 `ip.ticket` —— 不带 ticket 只会回 `auth error`。
     * 结果按 10 分钟缓存（与网页同口径），切网换出口后最多晚 10 分钟纠正。
     */
    private fun ipBlock(): JSONObject? {
        val now = System.currentTimeMillis()
        val cached = Prefs.statIp
        val cachedObj = if (cached.isNotBlank() && now - Prefs.statIpAt < IP_TTL) {
            runCatching { JSONObject(cached) }.getOrNull()
        } else {
            null
        }
        if (cachedObj != null) return cachedObj

        if (Prefs.statTicket.isBlank()) ensureTicket()
        val ticket = Prefs.statTicket
        if (ticket.isBlank()) return null

        val data = runCatching {
            val url = IP_URL + "?ticket=" + URLEncoder.encode(ticket, "UTF-8")
            val req = Request.Builder().url(url).header("User-Agent", ua()).build()
            client.newCall(req).execute().use { r ->
                if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()).optJSONObject("data") else null
            }
        }.getOrElse {
            Log.i(TAG, "查 IP 归属地失败：${it.message}")
            null
        } ?: return null

        Prefs.statIp = data.toString()
        Prefs.statIpAt = now
        return data
    }

    /** 手填了接口地址时不会走 config.json，这里单独补一次，只为拿 ticket */
    private fun ensureTicket() {
        if (Prefs.statTicket.isNotBlank()) return
        for (src in CONFIG_SOURCES) {
            val cfg = fetchConfig(src) ?: continue
            val t = cfg.optJSONObject("ip")?.optString("ticket").orEmpty()
            if (t.isNotBlank()) {
                Prefs.statTicket = t
                return
            }
        }
    }

    /** 逐条补发：成功一条删一条，遇到失败就停，剩下的留到下次 */
    private fun flush(): Boolean {
        val base = Prefs.statBase
        if (base.isBlank()) return false
        val list = readQueue()
        if (list.isEmpty()) return true
        val rest = mutableListOf<String>()
        var ok = true
        for (i in list.indices) {
            val body = list[i]
            if (!ok) {
                rest.add(body)
                continue
            }
            ok = post(base, body)
            if (!ok) rest.add(body)
        }
        writeQueue(rest)
        return ok
    }

    private fun post(base: String, body: String): Boolean {
        val req = Request.Builder()
            .url(base + API_PATH)
            .header("User-Agent", ua())
            .post(body.toRequestBody(jsonType))
            .build()
        return runCatching {
            client.newCall(req).execute().use { r ->
                mark(if (r.isSuccessful) "成功" else "HTTP ${r.code}")
                r.isSuccessful
            }
        }.getOrElse { e ->
            mark("失败：${e.message ?: e.javaClass.simpleName}")
            Log.i(TAG, "上报失败：${e.message}")
            false
        }
    }

    /** 记住最后一次结果，设置页直接读，省得为了看一眼状态去翻 logcat */
    private fun mark(result: String) {
        Prefs.statLastResult = "${clock.format(Date())} $result"
    }

    private fun appendToQueue(body: String) {
        val list = readQueue()
        list.add(body)
        writeQueue(list)
    }

    private fun readQueue(): MutableList<String> {
        if (!queueFile.exists()) return mutableListOf()
        return runCatching {
            val arr = JSONArray(queueFile.readText())
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    private fun writeQueue(list: List<String>) {
        quietly {
            val arr = JSONArray()
            list.takeLast(MAX_QUEUE).forEach { arr.put(it) }
            queueFile.writeText(arr.toString())
        }
    }

    /** 匿名安装 ID：10 位数字，和 PC 端网页埋点的 `cid` 同形，首次生成后一直复用 */
    private fun installId(): String {
        val cur = Prefs.statId
        if (cur.length == 10) return cur
        val id = (1_000_000_000L + Random.nextLong(9_000_000_000L)).toString()
        Prefs.statId = id
        return id
    }

    private fun versionName(): String = runCatching {
        val c = App.ctx()
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "-"
    }.getOrDefault("-")

    /**
     * User-Agent 只能是 ASCII：OkHttp 会直接拒掉带中文的 header
     * （曾经写成「直播监听工具-Android/1.0.0」，结果连 config.json 都拉不下来）。
     * 中文显示名只放在请求体的 `bs` 里，那是 JSON，不受限制。
     */
    private fun ua(): String = "LiveMonitoringRecordingAndroid/${versionName()} (Android ${ascii(Build.VERSION.RELEASE)}; " +
        "${ascii(Build.MANUFACTURER)} ${ascii(Build.MODEL)})"

    /** 把可能带中文的机型字段滤成 ASCII，免得 header 再次被拒 */
    private fun ascii(s: String?): String = (s ?: "").filter { it.code in 0x20..0x7E }.trim()

    /**
     * 机型名：优先读系统的商品名（小米/HyperOS 上 `ro.product.marketname` 就是「Redmi K70 Ultra」这种
     * 人话名字，而 `Build.MODEL` 只有「2407FRK8EC」这种内部代号），读不到再退回「厂商 + 型号」。
     */
    private fun deviceName(): String {
        val market = prop("ro.product.marketname").ifBlank { prop("ro.product.odm.marketname") }
        if (market.isNotBlank()) return market
        val maker = ascii(Build.MANUFACTURER)
        val model = ascii(Build.MODEL)
        return when {
            model.isBlank() -> maker
            maker.isBlank() -> model
            model.equals(maker, ignoreCase = true) -> model
            else -> "$maker $model"
        }
    }

    /** 读系统属性：`android.os.SystemProperties` 是隐藏 API，读不到就当空，别让上报挂掉 */
    private fun prop(key: String): String = runCatching {
        val m = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (m.invoke(null, key) as? String).orEmpty().trim()
    }.getOrDefault("")

    private const val TAG = "LiveMonitor"

    private const val APP_LABEL = "直播监听工具"
}
