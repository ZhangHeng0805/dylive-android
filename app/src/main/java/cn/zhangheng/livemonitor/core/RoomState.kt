package cn.zhangheng.livemonitor.core

import android.graphics.Bitmap
import cn.zhangheng.livemonitor.health.HealthMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 一个直播间的全部可见状态。
 *
 * 以前这些字段散在 [AppState] 的二十来个 MutableStateFlow 里，只能有一个房间；
 * 现在一个 [cn.zhangheng.livemonitor.session.RoomSession] 持有一份，界面按列表渲染，
 * 想同时监听几个房间就是几个 RoomState。
 */
data class RoomState(
    /** 直播间号（web_rid），同时作为会话的标识 */
    val rid: String,
    val nick: String = "",
    val title: String = "",
    /** 是否正在监听（轮询房间状态），和"录制"是两个独立开关 */
    val monitoring: Boolean = false,
    /** 主播是否在播 */
    val living: Boolean = false,
    /** 用户是否点了「开始录制」（可能还在等开播） */
    val recordWanted: Boolean = false,
    /** 是否真的在往文件里写流 */
    val recording: Boolean = false,
    /** 卡片状态胶囊上的那行字，口径与 PC 面板一致 */
    val status: String = "空闲",
    val quality: String = "-",
    /** 实时流规格（分辨率/帧率/编码/码率），录制中每秒刷新 */
    val spec: StreamSpec = StreamSpec(),
    /** 本场累计写入字节 */
    val bytes: Long = 0L,
    /** 本场累计录制毫秒（只算真正在写流的时间） */
    val recMs: Long = 0L,
    /** 本场录像目录：…/<主播>[<房间>]/<日期> */
    val sessionDir: String? = null,
    val online: String = "-",
    val totalUser: String = "",
    val likes: Long = 0L,
    val startAt: Long = 0L,
    /** 最近一次探测到房间数据的时间，卡片显示「更新于」；0 = 本轮还没刷过 */
    val lastRefreshAt: Long = 0L,
    /** A 路取流失败：只在卡片上露出「兜底取流」 */
    val aRouteFailed: Boolean = false,
    /** 主播头像：只在内存里显示，不落盘（RoomCache 里另有原始字节缓存） */
    val avatar: Bitmap? = null,
    /** 直播间封面图（内存显示） */
    val cover: Bitmap? = null,
    /** 封面落盘路径（录制时的「…封面.jpg」） */
    val coverPath: String? = null,
    val coverUrl: String = "",
    /** 本房间的健康检查快照；没在监听时为 null */
    val health: HealthMonitor.Snapshot? = null,
    /** 本房间的监听频率（秒）：每个房间可单独设，默认取全局 60 */
    val pollSec: Int = Prefs.DEFAULT_POLL_SEC,
    /** 本房间的下播后是否继续守下一场 */
    val loop: Boolean = true,
    /** 本房间开播是否自动开始录制 */
    val autoRec: Boolean = false,
    /**
     * 想录、但卡在「同时录制路数上限」上：本房间先只监听排队，
     * 别的房间停止录制腾出路数后自动补录（界面据此显示「排队等录制」）
     */
    val recWait: Boolean = false,
    /** 风控暂停：平台连续拦截，这个房间暂时不刷新（录制中的流不受影响） */
    val riskPaused: Boolean = false,
    /** 风控暂停剩余秒数，卡片上倒计时 */
    val riskRemainSec: Long = 0L,
    /** 暂停原因：验证码页 / HTTP拦截 / 空内容 / 风控文案 */
    val riskReason: String = "",
    /** 本房间累计被风控命中的次数 */
    val riskHits: Int = 0
)

/**
 * 会话注册表：Service 往里塞/更新/删房间，界面订阅 [rooms]。
 *
 * 只有 [cn.zhangheng.livemonitor.service.MonitorService] 会写，其他地方一律只读；
 * 「当前聚焦的房间」由界面设置，服务里不带房间号的动作都作用在它上面。
 */
object SessionHub {

    private val _rooms = MutableStateFlow<List<RoomState>>(emptyList())
    val rooms: StateFlow<List<RoomState>> = _rooms.asStateFlow()

    /** 界面正在看哪个房间（点卡片、进播放页都算） */
    private val _focusRid = MutableStateFlow("")
    val focusRid: StateFlow<String> = _focusRid.asStateFlow()

    /** 聚焦房间的状态；没有会话时为 null，界面按"空"渲染 */
    fun focus(): RoomState? = _rooms.value.firstOrNull { it.rid == _focusRid.value }
        ?: _rooms.value.firstOrNull()

    fun byRid(rid: String): RoomState? = _rooms.value.firstOrNull { it.rid == rid }

    fun setFocus(rid: String) {
        if (rid.isNotBlank()) _focusRid.value = rid
    }

    fun upsert(s: RoomState) {
        _rooms.update { list ->
            val idx = list.indexOfFirst { it.rid == s.rid }
            if (idx >= 0) list.toMutableList().also { it[idx] = s } else list + s
        }
        if (_focusRid.value.isBlank()) _focusRid.value = s.rid
    }

    fun remove(rid: String) {
        _rooms.update { list -> list.filterNot { it.rid == rid } }
        if (_focusRid.value == rid) {
            _focusRid.value = _rooms.value.firstOrNull()?.rid.orEmpty()
        }
    }

    fun clear() {
        _rooms.value = emptyList()
        _focusRid.value = ""
    }

    /** 拿一个房间的状态，没有就按缓存里的昵称/头像建一条（未监听态） */
    fun ensure(rid: String, nick: String = "", avatar: Bitmap? = null): RoomState {
        byRid(rid)?.let { return it }
        val s = RoomState(
            rid = rid, nick = nick, avatar = avatar, status = "未开启监听",
            pollSec = Prefs.pollSecOf(rid), loop = Prefs.loopOf(rid), autoRec = Prefs.autoRecordOf(rid)
        )
        upsert(s)
        if (_focusRid.value.isBlank()) _focusRid.value = rid
        return s
    }

    /** 就地改某个房间：会话内部都用它，省得每次手写 copy 一大串 */
    fun patch(rid: String, block: (RoomState) -> RoomState) {
        _rooms.update { list -> list.map { if (it.rid == rid) block(it) else it } }
    }
}
