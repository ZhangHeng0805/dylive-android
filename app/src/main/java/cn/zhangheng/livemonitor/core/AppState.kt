package cn.zhangheng.livemonitor.core

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局状态。
 *
 * 多房间之后这里只留「跨房间」的东西：运行日志、刷新间隔、最近监听、兜底取流地址、服务级状态胶囊。
 * 原来那二十来个房间字段（living / bytes / recMs / spec / sessionDir …）已经搬到 [RoomState]，
 * 一个房间一份；下面这些同名 Flow 是从「当前聚焦房间」派生出来的只读视图，
 * 让还没改成多卡片的老界面（首页卡片、播放页）零改动继续读。
 */
object AppState {

    /** 服务级状态胶囊（顶部那个「监听中 / 录制中」） */
    val status = MutableStateFlow("空闲")

    /** 未开播时的探测间隔（秒），界面上的「刷新 60s」跟着它走，设置页改完即时刷新 */
    val pollSec = MutableStateFlow(Prefs.DEFAULT_POLL_SEC)

    val logs = MutableStateFlow<List<String>>(emptyList())

    /**
     * 一次性提示（房间数到上限、录制路数到上限这类），界面收下后弹 Toast 并清掉。
     * 带自增 id：同一句话连续触发两次也要能弹两次，不能靠文本去重。
     */
    data class Notice(val id: Long, val text: String)

    private val noticeSeq = java.util.concurrent.atomic.AtomicLong(0)
    val notice = MutableStateFlow<Notice?>(null)

    fun notifyUser(text: String) {
        if (text.isBlank()) return
        notice.value = Notice(noticeSeq.incrementAndGet(), text)
        log(text)
    }

    fun consumeNotice(id: Long) {
        if (notice.value?.id == id) notice.value = null
    }

    /**
     * 最近监听记录（对话框里点一条切台）。
     * 写盘统一走 Prefs.pushRecent / clearRecent，写完调 [syncRecents] 回写这里。
     */
    val recents = MutableStateFlow<List<Prefs.RecentRoom>>(emptyList())

    fun syncRecents() {
        recents.value = Prefs.recentRooms()
    }

    // ---------------------------------------------------------------- 日志

    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun log(msg: String) {
        // 同时在 logcat 里留一份：adb logcat -s LiveMonitor，真机排查不用盯着屏幕
        Log.i("LiveMonitor", msg)
        val line = "${fmt.format(Date())}  $msg"
        logs.value = (logs.value + line).takeLast(300)
    }

    /**
     * 房间级日志：界面行首带上「[昵称-房间号]」，多房间并行时一眼看出是哪一路在说话。
     * [nick] 传空就退回本地缓存的昵称（接口给过就存着），再没有就只写房间号。
     */
    fun logRoom(rid: String, nick: String? = null, msg: String) {
        val name = nick?.takeIf { it.isNotBlank() } ?: Prefs.cachedNick(rid)
        // 哔哩哔哩房间带平台标记（bili:21452505 → B站21452505），不然日志里和抖音同号分不清
        val short = RoomId.display(rid).replace(" ", "")
        val who = if (name.isBlank()) "[$short]" else "[$name-$short]"
        Log.i("LiveMonitor", "$who $msg")
        val line = "${fmt.format(Date())}  $who  $msg"
        logs.value = (logs.value + line).takeLast(300)
    }

    // ---------------------------------------------------------------- 兜底取流地址（按房间存）

    private val manualUrls = ConcurrentHashMap<String, String>()

    /** 兜底页捕获到 flv 地址后放到这里，对应房间下一轮优先使用 */
    fun captureStreamUrl(rid: String, u: String) {
        val key = rid.ifBlank { Prefs.webRid }
        val old = manualUrls.put(key, u)
        if (old != u) log("[$key] 兜底页捕获流地址：${u.take(90)}…")
    }

    fun peekStreamUrl(rid: String): String? = manualUrls[rid.ifBlank { Prefs.webRid }]

    fun takeStreamUrl(rid: String): String? = manualUrls.remove(rid.ifBlank { Prefs.webRid })

    // ---------------------------------------------------------------- 当前聚焦房间的只读视图

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val focusFlow: StateFlow<RoomState?> =
        combine(SessionHub.rooms, SessionHub.focusRid) { rooms, rid ->
            rooms.firstOrNull { it.rid == rid } ?: rooms.firstOrNull()
        }.stateIn(appScope, SharingStarted.Eagerly, null)

    val focusRoom: StateFlow<RoomState?> = focusFlow

    private fun <T> view(init: T, pick: (RoomState) -> T): StateFlow<T> =
        focusFlow.map { it?.let(pick) ?: init }.stateIn(appScope, SharingStarted.Eagerly, init)

    val webRid = view("") { it.rid }
    val living = view(false) { it.living }
    val recording = view(false) { it.recording }
    val monitoring = view(false) { it.monitoring }
    val recordWanted = view(false) { it.recordWanted }
    val aRouteFailed = view(false) { it.aRouteFailed }
    val bytes = view(0L) { it.bytes }
    val recMs = view(0L) { it.recMs }
    val quality = view("-") { it.quality }
    val spec = view(StreamSpec()) { it.spec }
    val sessionDir = view<String?>(null) { it.sessionDir }
    val nickName = view("") { it.nick }
    val title = view("") { it.title }
    val online = view("-") { it.online }
    val totalUser = view("") { it.totalUser }
    val likes = view(0L) { it.likes }
    val startAt = view(0L) { it.startAt }
    val coverPath = view<String?>(null) { it.coverPath }
    val cover = view<android.graphics.Bitmap?>(null) { it.cover }
    val avatar = view<android.graphics.Bitmap?>(null) { it.avatar }
    val lastRefreshAt = view(0L) { it.lastRefreshAt }

    /** 改当前聚焦房间（播放页、兜底页这类不带房间号的入口用） */
    fun patchFocus(block: (RoomState) -> RoomState) {
        val rid = SessionHub.focusRid.value
        if (rid.isNotBlank()) SessionHub.patch(rid, block)
    }

    fun focusRid(): String = SessionHub.focusRid.value
}
