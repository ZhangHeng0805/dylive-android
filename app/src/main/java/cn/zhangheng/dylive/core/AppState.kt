package cn.zhangheng.dylive.core

import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * 极简全局状态：P0 阶段不做 Room / DI，UI 直接订阅这里的 Flow。
 * 字段按 PC 端「直播监听面板」的房间卡片口径组织，方便两边界面对齐。
 */
object AppState {

    val status = MutableStateFlow("空闲")
    val living = MutableStateFlow(false)
    val recording = MutableStateFlow(false)

    /** 是否正在监听（轮询房间状态），和"录制"是两个独立开关 */
    val monitoring = MutableStateFlow(false)

    /** 未开播时的探测间隔（秒），界面上的「刷新 60s」跟着它走，设置页改完即时刷新 */
    val pollSec = MutableStateFlow(Prefs.DEFAULT_POLL_SEC)

    /** 用户是否点了「开始录制」（可能还在等开播），和 recording（真的在写文件）区分 */
    val recordWanted = MutableStateFlow(false)

    /** A 路（纯 HTTP 接口）取流失败：网络/风控/在播但没拿到地址。界面只在这种情况下露出「兜底取流」 */
    val aRouteFailed = MutableStateFlow(false)
    val logs = MutableStateFlow<List<String>>(emptyList())

    /** 本场录像目录（【星曦向荣】直播监听工具/抖音/主播[房间号]/日期） */
    val sessionDir = MutableStateFlow<String?>(null)
    val bytes = MutableStateFlow(0L)

    /**
     * 本场累计录制时长（毫秒），只统计真正在写流的时间：
     * 分段封片、断流重连的空档不计入，通知栏和卡片上的「已录制」都用它。
     */
    val recMs = MutableStateFlow(0L)
    val quality = MutableStateFlow("-")

    /** 录制时实时解析出来的流规格（分辨率/帧率/编码/码率），每秒刷新一次 */
    val spec = MutableStateFlow(StreamSpec())

    val nickName = MutableStateFlow("")
    val title = MutableStateFlow("")
    val coverUrl = MutableStateFlow("")

    /** 封面下好后的本地路径，UI 直接解码显示 */
    val coverPath = MutableStateFlow<String?>(null)

    /** 主播头像：只在内存里给界面显示，不落盘、不进归档，进程结束就没了 */
    val avatar = MutableStateFlow<Bitmap?>(null)

    /** 直播间封面：同样只在内存显示；录制时另一份 jpg 落到场次目录（coverPath） */
    val cover = MutableStateFlow<Bitmap?>(null)
    val online = MutableStateFlow("-")

    /** 总观看（累计看过），接口给「32.3万」这种展示值，原样显示 */
    val totalUser = MutableStateFlow("")

    /** 点赞数原始数字，界面按 PC 端 formatNumber 口径格式化成「5.4万」 */
    val likes = MutableStateFlow(0L)
    val startAt = MutableStateFlow(0L)

    /** 当前监听的房间号 */
    val webRid = MutableStateFlow("")

    /** 最近一次探测到房间数据的时间，卡片上显示「更新于 20:31:02」；0 = 本轮还没刷过 */
    val lastRefreshAt = MutableStateFlow(0L)

    /** 手动刷新计数：卡片上的刷新按钮 +1，正在等待的轮询立刻重跑一轮 */
    val refreshEpoch = java.util.concurrent.atomic.AtomicLong(0)

    fun requestRefresh() {
        refreshEpoch.incrementAndGet()
    }

    /**
     * 最近监听记录（对话框里点一条切台）。
     * 写盘统一走 Prefs.pushRecent / clearRecent，写完调 [syncRecents] 回写这里，
     * 服务补到昵称时界面上的列表不用重开对话框就能刷成真名。
     */
    val recents = MutableStateFlow<List<Prefs.RecentRoom>>(emptyList())

    fun syncRecents() {
        recents.value = Prefs.recentRooms()
    }

    /** 监听日志落地点：服务里挂上去，AppState.log 会顺手写进 xxx监听.log */
    @Volatile
    var fileSink: ((String) -> Unit)? = null

    private val manualUrl = AtomicReference<String?>(null)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun log(msg: String) {
        // 同时在 logcat 里留一份：adb logcat -s DyLive，真机排查不用盯着屏幕
        Log.i("DyLive", msg)
        fileSink?.invoke(msg)
        val line = "${fmt.format(Date())}  $msg"
        logs.value = (logs.value + line).takeLast(300)
    }

    /** 兜底页捕获到 flv 地址后放到这里，Service 下一轮优先使用。后抓到的覆盖前面的（用户换清晰度） */
    fun captureStreamUrl(u: String) {
        val old = manualUrl.getAndSet(u)
        if (old != u) log("兜底页捕获流地址：${u.take(90)}…")
    }

    fun peekStreamUrl(): String? = manualUrl.get()

    fun takeStreamUrl(): String? = manualUrl.getAndSet(null)

    /**
     * 本场结束（主播下播）但还要继续守着等下一场时，清掉这一场的实时数据：
     * 开始时间 / 在线 / 总观看 / 点赞 / 清晰度 / 流规格 / 已录字节 / 本场目录 / 封面。
     * 不动 living / recordWanted / 标题 / 昵称 / 头像 ——「接着等下一场」的意图和房间信息要留着，
     * 否则卡片挂着上一场的数字，看着像还在播。
     */
    fun clearSessionInfo() {
        online.value = "-"
        totalUser.value = ""
        likes.value = 0L
        quality.value = "-"
        spec.value = StreamSpec()
        startAt.value = 0L
        bytes.value = 0L
        recMs.value = 0L
        sessionDir.value = null
        coverUrl.value = ""
        cover.value = null
        coverPath.value = null
        // 这一场的「更新于」也一并清掉：卡片既然写着等待下一场，就别挂上一场的刷新时间
        lastRefreshAt.value = 0L
    }

    /**
     * 停止监听后清空「开播信息」：开始时间 / 当前在线 / 清晰度 / 标题 / 封面 / 本场目录 / 已录字节。
     * 只留主播昵称和头像（那是缓存的房间信息，不是这一场的直播状态），
     * 否则卡片会挂着上一场的数字，看着像还在播。
     */
    fun clearLiveInfo() {
        living.value = false
        recording.value = false
        recordWanted.value = false
        aRouteFailed.value = false
        title.value = ""
        online.value = "-"
        totalUser.value = ""
        likes.value = 0L
        quality.value = "-"
        spec.value = StreamSpec()
        startAt.value = 0L
        bytes.value = 0L
        recMs.value = 0L
        sessionDir.value = null
        coverUrl.value = ""
        cover.value = null
        coverPath.value = null
        manualUrl.set(null)
        // 停止监听后不再刷新，卡片上也不该再显示上一次的「更新于」
        lastRefreshAt.value = 0L
    }
}
