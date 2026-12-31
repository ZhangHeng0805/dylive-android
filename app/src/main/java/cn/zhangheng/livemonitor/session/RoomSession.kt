package cn.zhangheng.livemonitor.session

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import cn.zhangheng.livemonitor.core.AppState
import cn.zhangheng.livemonitor.core.Archive
import cn.zhangheng.livemonitor.core.FlvProbe
import cn.zhangheng.livemonitor.core.Http
import cn.zhangheng.livemonitor.core.Prefs
import cn.zhangheng.livemonitor.core.Quality
import cn.zhangheng.livemonitor.core.RecQuality
import cn.zhangheng.livemonitor.core.RoomCache
import cn.zhangheng.livemonitor.core.RoomId
import cn.zhangheng.livemonitor.core.RoomState
import cn.zhangheng.livemonitor.core.RiskControl
import cn.zhangheng.livemonitor.core.SessionHub
import cn.zhangheng.livemonitor.core.StreamSpec
import cn.zhangheng.livemonitor.core.pickFlvBy
import cn.zhangheng.livemonitor.core.quietly
import cn.zhangheng.livemonitor.health.HealthLevel
import cn.zhangheng.livemonitor.health.HealthMonitor
import cn.zhangheng.livemonitor.record.StopReason
import cn.zhangheng.livemonitor.resolve.Resolvers
import cn.zhangheng.livemonitor.resolve.ResolveResult
import cn.zhangheng.livemonitor.resolve.StreamOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 一个直播间的监听 + 录制会话。
 *
 * 从原来的 `MonitorService` 里整体搬出来：以前服务本身就是"这个房间"（`running / recordWanted /
 * activeCall / logFile` 都是服务字段），只能有一个；现在一个房间一个会话，服务只当宿主。
 */
class RoomSession(
    val rid: String,
    private val host: SessionHost
) {

    companion object {
        private const val MAX_RETRY = 10
        private const val BUF_SIZE = 256 * 1024

        /** 兜底取流地址没有档位，用这个假档位名，画质检测跳过它 */
        private const val MANUAL_QUALITY = "manual"

        /**
         * 画质切换确认次数：候选档位要连续这么多个监听周期都一致才真切，
         * 避免抖音实时档位抖动（原画、蓝光来回出现）把一场直播切成一堆小文件。
         * 与 PC 端 MonitorMain.QUALITY_SWITCH_CONFIRM_COUNT 一致。
         */
        private const val QUALITY_CONFIRM = Prefs.REC_QUALITY_CONFIRM
    }

    private val scope: CoroutineScope get() = host.scope

    /** 用户在监听这个房间（轮询中） */
    @Volatile
    var running = false
        private set

    /** 用户要录制；和 running 分开，停录制不影响监听 */
    @Volatile
    var recordWanted = false
        private set

    /** 本场被用户手动停过录制：即使开了「开播自动录制」也不再自动开，下播或换台后恢复 */
    @Volatile
    private var autoRecBlocked = false

    /**
     * 想录但被「同时录制路数上限」挡回来了：本房间只监听排队，
     * 别的房间腾出路数后（[SessionHost.onRecordSlotFree]）自动补录。
     * 和 [autoRecBlocked] 分开——那是用户亲手动停的，不能自己反悔。
     */
    @Volatile
    private var recQueued = false

    /** 上一轮是否在播：用来识别「开播 → 下播」的跳变，避免首轮探测就误报下播 */
    @Volatile
    private var wasLiving = false

    /**
     * 上次记进日志的「未开播」原因。
     * 未开播是常态：每轮都记一条，几十轮就把开播/下播、封片、告警这些关键日志挤出 300 条窗口，
     * 所以只在第一次和原因真的变了时记一条，其它轮次安静等待。
     */
    @Volatile
    private var lastOfflineWhy: String? = null

    /** 本场已封片分段的累计录制毫秒（分段/重连的空档不计） */
    @Volatile
    private var recAccMs = 0L

    /** 当前这一段开始写流的时刻 */
    @Volatile
    private var segStartAt = 0L

    @Volatile
    private var activeCall: Call? = null

    /**
     * 录制中检测到的换档目标：画质检测协程写它、并把当前拉流断掉，
     * 这一段收尾封片后由 recordSession 统一「换新地址重开一段」。
     */
    @Volatile
    private var switchTarget: StreamOption? = null

    /** 健康检查要求重开一段（体积停滞自动重启） */
    @Volatile
    private var healthRestart = false

    /** 当前这场录像的 xxx监听.log */
    @Volatile
    private var logFile: File? = null
    private val logLock = Any()

    /** 头像/封面按 URL 记住上次加载的，避免每轮轮询都重下 */
    @Volatile
    private var avatarKey = ""
    private var avatarJob: Job? = null
    @Volatile
    private var coverKey = ""
    private var coverJob: Job? = null

    /** 待上报「开始监听」的房间：等首轮接口回来再发，第一次听新房间也能带上昵称 */
    @Volatile
    private var statPending = false
    @Volatile
    private var statPendingAt = 0L

    /** 本会话自己的即时唤醒（手动刷新 / 刚点开始录制） */
    private val wakeMark = AtomicLong(0)

    /** 风控暂停/降频的日志只打一次，别每秒刷屏 */
    @Volatile
    private var riskPausedLogged = false
    @Volatile
    private var slowdownLogged = false

    private var mainJob: Job? = null

    /** 健康快照 → RoomState 的同步协程 */
    private var healthSyncJob: Job? = null

    /** 每个房间自己一份体检，计数和冷却互不干扰 */
    val health = HealthMonitor(
        rid = rid,
        scope = host.scope,
        input = ::healthInput,
        log = ::log,
        onRestartRecording = ::restartRecordingByHealth,
        notifyAlert = host::notifyHealth,
        pollSec = { state().pollSec }
    )

    // ---------------------------------------------------------------- 状态读写

    fun state(): RoomState = SessionHub.byRid(rid) ?: RoomState(rid)

    private fun patch(block: (RoomState) -> RoomState) = SessionHub.patch(rid, block)

    /** 本房间的探测间隔：每个房间可以不一样，改设置后下一轮立即生效 */
    private fun pollDelayMs(): Long = state().pollSec.coerceAtLeast(Prefs.POLL_MIN) * 1000L

    /**
     * 本轮实际等待：配置值 + 0~20% 随机抖动（只会变慢，不会比配置更密），再乘平台风控降频倍率。
     * 和 PC 端 `RoomMonitor.jitteredDelaySec` 同口径：固定 sleep 会让同时启动的房间相位长期一致，
     * 每隔一轮堆出一次「全体一起发请求」的尖峰；风控看的是短窗口内的请求密度，脉冲比均匀更像机器。
     */
    private fun effectivePollDelayMs(): Long {
        val base = pollDelayMs()
        val factor = RiskControl.slowdownFactor()
        val jittered = base + Random.nextLong(base / 5 + 1)
        if (factor <= 1.0) {
            if (slowdownLogged) {
                slowdownLogged = false
                log("平台风控降频已结束，刷新间隔恢复到 ${base / 1000}s")
            }
            return jittered
        }
        val slow = (jittered * factor).toLong()
        if (!slowdownLogged) {
            slowdownLogged = true
            log(
                "平台风控命中率过高，已降频：刷新间隔 ${base / 1000}s → ${slow / 1000}s，" +
                    "持续 ${RiskControl.slowdownRemainSec()}s"
            )
        }
        return slow
    }

    /** 风控暂停：暂停期内每秒刷一次剩余时间，别的什么都不做（录制中的流不受影响） */
    private suspend fun sleepWhilePaused(gate: RiskControl.Gate) {
        patch {
            it.copy(
                riskPaused = true, riskRemainSec = gate.remainSec, riskReason = gate.reason,
                riskHits = RiskControl.stateOf(rid).hits
            )
        }
        sleepOrWait(minOf(gate.remainSec * 1000L, 1_000L))
    }

    /**
     * 录制断流后、重取地址前先过风控门禁：暂停期内按秒等待，不敲接口也不消耗重连次数。
     * 返回 false 表示会话已经被停止。
     */
    private suspend fun waitRiskGate(): Boolean {
        var gate = RiskControl.gate(rid)
        if (!gate.skip) {
            if (state().riskPaused) patch { it.copy(riskPaused = false, riskRemainSec = 0L) }
            return running && recordWanted
        }
        log("风控暂停中（${gate.reason}），剩余 ${gate.remainSec}s：等暂停结束再重连，不消耗重连次数")
        while (running && recordWanted && gate.skip) {
            sleepWhilePaused(gate)
            gate = RiskControl.gate(rid)
        }
        patch { it.copy(riskPaused = false, riskRemainSec = 0L) }
        return running && recordWanted
    }

    /** 房间级设置的写入口：改完同时落到 Prefs 和 RoomState，界面立刻反映 */
    fun applyRoomSettings(pollSec: Int? = null, loop: Boolean? = null, autoRec: Boolean? = null) {
        pollSec?.let { Prefs.setPollSecOf(rid, it) }
        loop?.let { Prefs.setLoopOf(rid, it) }
        autoRec?.let { Prefs.setAutoRecordOf(rid, it) }
        patch {
            it.copy(
                pollSec = pollSec ?: it.pollSec,
                loop = loop ?: it.loop,
                autoRec = autoRec ?: it.autoRec
            )
        }
        // 改频率/自动录制后，正在等的那一轮尽早按新设置跑
        wakeMark.incrementAndGet()
    }

    private fun healthInput() = state().let {
        HealthMonitor.HealthInput(it.living, it.recordWanted, it.recording, it.bytes, it.nick)
    }

    /**
     * 把本房间的健康快照同步进 RoomState。
     *
     * HealthMonitor 自己只维护一份内部快照，界面读的是 SessionHub 里的房间状态
     * （多房间后不能再是全局 object 的单一快照），所以要有人把它搬过去。
     */
    private fun syncHealthToState() {
        healthSyncJob?.cancel()
        healthSyncJob = host.scope.launch {
            health.snapshot.collect { snap ->
                patch { it.copy(health = snap) }
            }
        }
    }

    /** 写运行日志：全局滚动日志（带「[昵称-房间号]」前缀）+ 本房间的「…监听.log」 */
    fun log(msg: String) {
        AppState.logRoom(rid, state().nick, msg)
        val f = logFile ?: return
        synchronized(logLock) { quietly { f.appendText("${Archive.logTime()} : $msg\n") } }
    }

    fun setRecordWanted(v: Boolean) {
        // 开录前先问宿主「还能不能再起一路」：多房间并行时同时录制路数有上限
        if (v && !recordWanted && !host.canStartRecord(rid)) {
            // 只在第一次被挡时提示，不然排队期间每轮都试一次、Toast 会一直冒
            val firstTime = !recQueued
            recQueued = true
            patch { it.copy(recWait = true) }
            log("同时录制已达上限 ${Prefs.maxRec} 路，本房间先只监听排队，空出名额后自动补录")
            if (firstTime) AppState.notifyUser("同时录制已达 ${Prefs.maxRec} 路上限，本房间排队等空位")
            host.onStateChanged()
            return
        }
        recQueued = false
        recordWanted = v
        patch { it.copy(recordWanted = v, recWait = false) }
        host.onStateChanged()
    }

    fun requestRefresh() {
        wakeMark.incrementAndGet()
    }

    fun cancelActiveCall() {
        quietly { activeCall?.cancel() }
    }

    // ---------------------------------------------------------------- 生命周期

    /** 起监听（[withRecord] = 点了「开始录制」，开播即录） */
    fun start(withRecord: Boolean) {
        if (running) {
            if (withRecord) {
                autoRecBlocked = false
                setRecordWanted(true)
                log("已开启录制：开播即录")
                wakeMark.incrementAndGet()
            }
            host.onStateChanged()
            return
        }
        running = true
        // 重新起监听时才算「本场从头看」：上一场在播的痕迹不能带过来，
        // 否则第一轮探测到仍在播会被当成没开播过，多发一条开播提醒
        wasLiving = false
        if (withRecord) {
            autoRecBlocked = false
            setRecordWanted(true)
        }
        patch { it.copy(status = "启动中", monitoring = true) }
        mainJob = scope.launch { monitorLoop() }
    }

    /** 用户点了停止：先收尾（等分段封片），真正删除会话由宿主决定 */
    fun requestStop() {
        if (!running) return
        running = false
        setRecordWanted(false)
        patch { it.copy(status = "停止中…") }
        log("正在停止：等待当前分段封片")
        clearLiveInfo()
        // 这里不能把 wasLiving 清掉：正在飞的那一轮探测回来时，wasLiving 还是 true，
        // 才不会被当成「刚开播」再发一条开播提醒（之前清掉就踩了这个坑）
        // 只打断读流，让录制协程把这一段 close 掉交给封片，不 cancel 主循环
        cancelActiveCall()
    }

    /** 会话主循环是否还在跑，宿主用它判断收尾等多久 */
    fun isRunning(): Boolean = mainJob?.isActive == true

    /** 只停录制，监听继续跑 */
    fun requestStopRecording() {
        // 用户主动停的：本场别再自动开录，否则「停止」按钮等于没用
        autoRecBlocked = true
        recQueued = false
        setRecordWanted(false)
        if (state().recording) {
            patch { it.copy(status = "停止录制中…") }
            log("停止录制：当前分段封片后继续监听")
            cancelActiveCall()
        } else {
            log("当前没有在录制")
        }
        host.onStateChanged()
    }

    /**
     * 会话彻底结束：清成「已停止」，保留主播昵称与头像（那是缓存的房间信息）。
     * 房间本身留在列表里，用户随时可以再点开始监听；真要删掉由界面显式移除。
     */
    fun dispose() {
        running = false
        recordWanted = false
        health.stop()
        healthSyncJob?.cancel()
        healthSyncJob = null
        avatarJob?.cancel()
        coverJob?.cancel()
        patch {
            it.copy(
                monitoring = false, living = false, recording = false, recordWanted = false,
                status = "已停止", aRouteFailed = false, health = null,
                title = "", online = "-", totalUser = "", likes = 0L, quality = "-",
                spec = StreamSpec(), startAt = 0L, bytes = 0L, recMs = 0L, sessionDir = null,
                coverUrl = "", cover = null, coverPath = null, lastRefreshAt = 0L
            )
        }
        AppState.takeStreamUrl(rid)
    }

    // ---------------------------------------------------------------- 状态清理

    /**
     * 本场结束（主播下播）但还要继续守着等下一场时，清掉这一场的实时数据：
     * 开始时间 / 在线 / 总观看 / 点赞 / 清晰度 / 流规格 / 已录字节 / 本场目录 / 封面。
     * 不动 living / recordWanted / 标题 / 昵称 / 头像 ——「接着等下一场」的意图和房间信息要留着。
     */
    private fun clearSessionInfo() {
        patch {
            it.copy(
                online = "-", totalUser = "", likes = 0L, quality = "-", spec = StreamSpec(),
                startAt = 0L, bytes = 0L, recMs = 0L, sessionDir = null,
                coverUrl = "", cover = null, coverPath = null, lastRefreshAt = 0L
            )
        }
    }

    /**
     * 停止监听后清空「开播信息」，只留主播昵称和头像（那是缓存的房间信息，不是这一场的直播状态）。
     */
    private fun clearLiveInfo() {
        patch {
            it.copy(
                living = false, recording = false, recordWanted = false, aRouteFailed = false,
                title = "", online = "-", totalUser = "", likes = 0L, quality = "-",
                spec = StreamSpec(), startAt = 0L, bytes = 0L, recMs = 0L, sessionDir = null,
                coverUrl = "", cover = null, coverPath = null, lastRefreshAt = 0L
            )
        }
        AppState.takeStreamUrl(rid)
    }

    // ---------------------------------------------------------------- 主循环

    /** 等待 ms，期间网络恢复、手动刷新或即时指令就提前返回 */
    private suspend fun sleepOrWait(ms: Long) {
        val deadline = System.currentTimeMillis() + ms
        val markNet = host.netEpoch()
        val markWake = host.wakeEpoch()
        val markRefresh = wakeMark.get()
        while (running) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return
            delay(minOf(left, 1_000L))
            if (host.wakeEpoch() != markWake) {
                log("收到即时指令，立即重试")
                return
            }
            if (wakeMark.get() != markRefresh) {
                log("手动刷新：跳过等待，立即重跑一轮")
                return
            }
            if (host.netEpoch() != markNet) {
                log("检测到网络恢复，立即重试")
                return
            }
        }
    }

    private fun markStatPending() {
        statPending = true
        statPendingAt = System.currentTimeMillis()
    }

    /** 首轮结果到手后补发「开始监听」（带昵称 + 房间号）；之后都是空操作 */
    private fun flushStatPending(r: ResolveResult) {
        if (!statPending) return
        val fresh = r.nickName.isNotBlank() || !r.retryable
        if (!fresh && System.currentTimeMillis() - statPendingAt < 120_000) return
        statPending = false
        val nick = r.nickName.ifBlank { state().nick }
        cn.zhangheng.livemonitor.core.UsageReporter.monitorStart(rid, nick)
    }

    private suspend fun monitorLoop() {
        patch { it.copy(monitoring = true, aRouteFailed = false) }
        log("开始监听 ${RoomId.display(rid)}，探测间隔 ${state().pollSec}s")
        Prefs.webRid = rid
        Prefs.pushRecent(rid)
        log(
            if (Archive.hasAllFiles()) "归档目录：${Archive.root().absolutePath}"
            else "未开启「所有文件访问」，录像先存 ${Archive.root().absolutePath}"
        )
        restoreRoomInfo()
        markStatPending()
        host.onStateChanged()
        health.start()
        syncHealthToState()
        if (Prefs.healthEnabled) {
            log(
                "健康检查已开启：录制启动/停滞/反复异常、磁盘空间、监听刷新，" +
                    "每 ${Prefs.HEALTH_TICK_SEC} 秒体检一次"
            )
        }

        var failCount = 0
        // 开播提醒只看 wasLiving 的跳变（未播 → 在播），不再单独记 liveLogged：
        // 录制结束/被手动停止后下一轮探测到仍在播，wasLiving 还是 true，就不会重复发开播提醒

        // 启动时先立即探一轮，之后每轮才按「配置间隔 + 抖动」等待：对齐 PC 端的两段行为——
        // MonitorMain.start() 进循环前先 refresh 一次把昵称/头像取回来（卡片马上有「更新于」），
        // RoomMonitor.run() 的循环则是 do { awaitNextRound(); refresh() }，之后每轮都带随机间隔。
        var firstRound = true

        while (running) {
            // 首轮不等，从第二轮起先睡（含抖动）再探测，几个房间之间自然错峰
            if (!firstRound) sleepOrWait(effectivePollDelayMs())
            firstRound = false
            // 兜底页抓到的地址：只有在要录制时才用
            val manual = AppState.takeStreamUrl(rid)
            if (manual != null && recordWanted) {
                log("使用兜底地址开录")
                patch { it.copy(aRouteFailed = false) }
                recordSession(null, manual)
                patch { it.copy(living = false, quality = "-", status = if (running) "等待开播" else "已停止") }
                continue
            }

            // 风控门禁：这个房间被连续拦截后暂停刷新，暂停期内一次请求都不发
            val gate = RiskControl.gate(rid)
            if (gate.skip) {
                if (!riskPausedLogged) {
                    riskPausedLogged = true
                    log(
                        "风控暂停：${gate.reason}，${gate.remainSec}s 内不再请求接口" +
                            "（录制中的流不受影响，暂停结束后自动恢复）"
                    )
                    host.onStateChanged()
                }
                sleepWhilePaused(gate)
                continue
            }
            if (riskPausedLogged) {
                riskPausedLogged = false
                log("风控暂停结束，恢复按 ${pollDelayMs() / 1000}s 探测")
                patch { it.copy(riskPaused = false, riskRemainSec = 0L) }
                host.onStateChanged()
            }

            val roundStart = System.currentTimeMillis()
            val r = Resolvers.resolve(rid)
            // 点「停止监听」时这一轮请求可能还在飞，回来已经是停止之后了：
            // 结果直接丢掉，别拿它当「刚开播 / 刚下播」去发提醒
            if (!running) break
            // 这一轮结束：命中与否交给 RiskControl 记窗口 + 清连续分
            RiskControl.finishRound(rid, roundStart)
            // 不管开播没开播，这一轮探测回来的时间就是卡片上的「更新于」
            patch { it.copy(lastRefreshAt = System.currentTimeMillis()) }
            if (r.retryable) health.noteRefreshFail(r.error ?: "未知原因") else health.noteRefreshOk()
            flushStatPending(r)

            if (r.living && r.streams.isNotEmpty()) {
                failCount = 0
                // 开播了：上一场留下的「未开播原因」作废，下一场再未开播要重新记一条
                lastOfflineWhy = null
                patch { it.copy(aRouteFailed = false) }
                if (r.avatarUrl.isNotBlank()) loadAvatar(r.avatarUrl, rid)
                if (r.coverUrl.isNotBlank()) loadCoverImage(r.coverUrl, rid)
                if (r.nickName.isNotBlank()) patch { it.copy(nick = r.nickName) }
                if (r.title.isNotBlank()) patch { it.copy(title = r.title) }
                if (r.nickName.isNotBlank()) {
                    // 昵称/标题拿到就记下来，下次开监听/开录制先显示缓存
                    Prefs.saveRoomInfo(rid, r.nickName, r.title)
                    syncRecentNick(rid, r.nickName)
                }
                patch {
                    it.copy(
                        online = r.userCount.ifBlank { "-" },
                        totalUser = r.totalUser,
                        likes = r.likeCount,
                        living = true,
                        quality = Quality.zh(
                            (r.streams.pickFlvBy(Prefs.recQuality) ?: r.streams.first()).quality
                        )
                    )
                }
                if (!wasLiving && running) {
                    // 本场开播时间：只监听不录制时卡片的「开始时间」也不会是空的
                    patch { it.copy(startAt = System.currentTimeMillis()) }
                    // 人数口径两平台不同：抖音给在线/总观看/点赞，哔哩哔哩只有一个人气值，
                    // 空的那几项干脆不写，省得日志里出现「总观看人数：」
                    val nums = buildString {
                        append("在线人数：${r.userCount.ifBlank { "—" }}")
                        if (r.totalUser.isNotBlank()) append("，总观看人数：${r.totalUser}")
                        if (r.likeCount > 0) append("，点赞数：${r.likeCount}")
                    }
                    log(
                        "开播：${r.nickName.ifBlank { "无昵称" }} ｜ ${r.title.take(30)} ｜ $nums"
                    )
                    host.onEvent(true, rid)
                }
                wasLiving = true

                // 开播自动录制 / 排队补录：
                // 前者按本房间的开关，后者是被「同时录制上限」挡回来、等别人腾名额的
                if (!recordWanted && !autoRecBlocked && (state().autoRec || recQueued)) {
                    if (recQueued && !host.canStartRecord(rid)) {
                        // 名额还没空出来，这轮继续只监听，不去碰拉流
                    } else {
                        log(
                            if (recQueued) "录制名额空出来了，按排队自动开始录制"
                            else "检测到开播，按本房间设置自动开始录制"
                        )
                        autoRecBlocked = false
                        recQueued = false
                        setRecordWanted(true)
                    }
                }

                if (recordWanted) {
                    recordSession(r, null)
                    patch { it.copy(living = false, quality = "-", status = if (running) "等待开播" else "已停止") }
                    log(if (recordWanted) "本场结束，继续监听" else "录制已停止，继续监听")
                } else {
                    patch { it.copy(status = "直播中（未录制）") }
                    host.onStateChanged()
                }
            } else {
                failCount++
                patch { it.copy(living = false, status = "等待开播") }
                // 上一轮还在播、这一轮明确未开播 = 主播下播，发一次下播提醒。
                // 网络/风控失败（retryable）不算下播，否则断网一次就误报
                if (wasLiving && !r.retryable && running) {
                    wasLiving = false
                    autoRecBlocked = false
                    // 上一场真的结束了：连「要录制」的意图一起清掉，卡片回到和「监听中」一致的
                    // 等待开播态——不留「● 待录制」标签和「停止录制」按钮。
                    // 下一场开播是否自动录，只看本房间的「开播自动录制」开关。
                    if (recordWanted || state().recordWanted) {
                        log("上一场已结束，录制开关一并复位（等待下一场）")
                        setRecordWanted(false)
                    }
                    clearSessionInfo()
                    host.onEvent(false, rid)
                    // 没开「循环监听」：这一场播完就收工，不再干等下一场
                    if (!state().loop) {
                        log("本场已结束，本房间「循环监听」关闭，停止监听")
                        running = false
                        health.stop()
                        host.onSessionFinished(rid)
                        return
                    }
                }
                patch { it.copy(aRouteFailed = r.retryable) }
                val why = r.error ?: "未知原因"
                if (r.avatarUrl.isNotBlank()) loadAvatar(r.avatarUrl, rid)
                if (r.coverUrl.isNotBlank()) loadCoverImage(r.coverUrl, rid)
                if (r.nickName.isNotBlank()) {
                    patch { it.copy(nick = r.nickName) }
                    // 未开播也要缓存主播名：接口只在 data.user 里给，拿到了就记下来
                    Prefs.saveRoomInfo(rid, r.nickName, r.title.ifBlank { Prefs.cachedTitle(rid) })
                    syncRecentNick(rid, r.nickName)
                }
                // 未开播是常态：只在第一次探测、以及原因真的变了时记一条，
                // 别每轮（或每 10 轮）刷一条把开播/下播/封片/告警挤出日志窗口
                if (why != lastOfflineWhy) {
                    val first = lastOfflineWhy == null
                    lastOfflineWhy = why
                    log(if (first) "等待开播：$why" else "等待开播原因变了：$why（已连续 $failCount 轮）")
                }
                // 通知内容只跟状态走，不把失败原因塞进去（不然和定时刷新互相打架）
                host.onStateChanged()
            }
        }
        patch { it.copy(monitoring = false, aRouteFailed = false, riskPaused = false, riskRemainSec = 0L) }
        health.stop()
    }

    // ---------------------------------------------------------------- 录制

    private suspend fun recordSession(first: ResolveResult?, manualUrl: String?) {
        val openedAt = System.currentTimeMillis()
        // 兜底开录时拿不到接口里的主播信息，退回界面已识别的 → 缓存里的
        val nick = first?.nickName.orEmpty().ifBlank { state().nick }.ifBlank { Prefs.cachedNick(rid) }
        val title = first?.title.orEmpty().ifBlank { state().title }.ifBlank { Prefs.cachedTitle(rid) }
        val dir = Archive.sessionDir(nick, rid, openedAt)
        dir.mkdirs()
        val base = Archive.baseName(nick, title, openedAt, rid)
        logFile = Archive.logFile(dir, base)

        patch {
            it.copy(
                sessionDir = dir.absolutePath, startAt = openedAt, bytes = 0L, recMs = 0L,
                spec = StreamSpec(), nick = nick, title = title,
                coverUrl = first?.coverUrl.orEmpty(),
                online = first?.userCount?.ifBlank { "-" } ?: "-",
                totalUser = first?.totalUser.orEmpty(),
                likes = first?.likeCount ?: 0L
            )
        }
        recAccMs = 0L
        segStartAt = 0L

        // 监听.log 表头：与 PC 端一致（首行【主播】 - 标题，随后各档流地址）
        quietly {
            val head = buildString {
                appendLine("【${nick.ifBlank { "未知主播" }}】 - $title")
                appendLine("直播流地址：")
                val ss = first?.streams.orEmpty()
                if (ss.isEmpty()) appendLine("暂未获取到直播流地址")
                else ss.forEach { appendLine("【${it.quality}】 ${it.url}") }
                appendLine()
            }
            logFile?.writeText(head)
        }
        downloadCover(first?.coverUrl.orEmpty(), Archive.coverFile(dir, base), nick)

        var current: StreamOption? = when {
            manualUrl != null -> StreamOption(MANUAL_QUALITY, manualUrl, false)
            else -> first?.streams?.pickFlvBy(Prefs.recQuality)
        }
        if (current == null) {
            log("接口本轮未给 flv 地址（只有 hls），稍后重试")
            logFile = null
            patch { it.copy(sessionDir = null) }
            return
        }

        var seg = 0
        var fails = 0
        // 画质切换候选状态，跨段保留（等同 PC 端 MonitorMain 的 pendingDefinition / appliedQuality）
        var pendQ: String? = null
        var pendCount = 0
        var applied = Prefs.recQuality

        /**
         * 录制中盯「应录画质」有没有变，对应 PC 端 MonitorMain.ensureRecorder 里那套检测：
         * 候选连续 [QUALITY_CONFIRM] 轮一致才真切，避免抖音实时档位抖动把一场切碎；
         * 用户自己改了录制画质档位则立即切，不走复验。
         */
        suspend fun watchQuality(curQ: String) {
            log("画质检测已开启：每 ${state().pollSec} 秒校验一次，当前录【${Quality.zh(curQ)}】")
            var miss = 0
            var judgePaused = false
            // 画质检测失败同样只在第一次和原因变化时记一条，别每 10 次刷屏
            var missWhy: String? = null
            while (running && recordWanted && switchTarget == null) {
                delay(effectivePollDelayMs())
                if (!running || !recordWanted || switchTarget != null) return
                // 风控暂停期内不校验画质：这一路同样是往接口发请求，先等暂停结束
                val gate = RiskControl.gate(rid)
                if (gate.skip) {
                    judgePaused = true
                    sleepWhilePaused(gate)
                    continue
                }
                if (judgePaused) {
                    judgePaused = false
                    log("风控暂停结束，恢复录制画质检测")
                }
                val roundStart = System.currentTimeMillis()
                val rr = Resolvers.resolve(rid)
                // 录制期间主循环是不刷新的（都在这条协程里），这一路的探测同样算「监听刷新」
                RiskControl.finishRound(rid, roundStart)
                if (rr.retryable) health.noteRefreshFail(rr.error ?: "未知原因")
                else health.noteRefreshOk()
                if (!currentCoroutineContext().isActive) return
                if (!rr.living || rr.streams.isEmpty()) {
                    miss++
                    val why = rr.error ?: "无流地址"
                    if (why != missWhy) {
                        missWhy = why
                        log("画质检测暂不可用（第 $miss 次）：$why")
                    }
                    continue
                }
                miss = 0
                patch {
                    it.copy(
                        online = rr.userCount.ifBlank { it.online },
                        totalUser = rr.totalUser.ifBlank { it.totalUser },
                        likes = if (rr.likeCount > 0) rr.likeCount else it.likes
                    )
                }

                val want = Prefs.recQuality
                val expected = rr.streams.pickFlvBy(want) ?: continue
                if (expected.quality == curQ) {
                    pendQ = null
                    pendCount = 0
                    continue
                }
                if (want != applied) {
                    // 手动改档：立即生效，和 PC 端 qualityChangedByUser 同义
                    applied = want
                    log("录制画质设置改为【${RecQuality.of(want).label}】，立即切换")
                    switchTarget = expected
                    cancelActiveCall()
                    return
                }
                if (pendQ != expected.quality) {
                    pendQ = expected.quality
                    pendCount = 0
                    log(
                        "录制画质候选变更为【${Quality.zh(expected.quality)}】，" +
                            "每 ${state().pollSec} 秒校验一次，需连续 $QUALITY_CONFIRM 次一致"
                    )
                    continue
                }
                pendCount++
                if (pendCount < QUALITY_CONFIRM) {
                    log("录制画质候选【${Quality.zh(expected.quality)}】校验 $pendCount/$QUALITY_CONFIRM 次一致，继续观察")
                    continue
                }
                log("录制画质候选【${Quality.zh(expected.quality)}】连续 $QUALITY_CONFIRM 次校验一致，确认切换")
                switchTarget = expected
                cancelActiveCall()
                return
            }
        }

        while (running && recordWanted) {
            val opt = current ?: break
            seg++
            val file = Archive.segmentFile(dir, base, seg)
            patch { it.copy(status = "录制中（第 $seg 段）", recording = true, quality = Quality.zh(opt.quality)) }
            log("开始第 $seg 段：${Quality.zh(opt.quality)}")

            switchTarget = null
            // 每一段真正开始都通知一次健康检查：体积基线据此重建
            health.noteSegmentStart()
            // 兜底地址没有档位可比，跳过画质检测
            val watcher = if (opt.quality == MANUAL_QUALITY) null
            else scope.launch(Dispatchers.IO) { watchQuality(opt.quality) }

            val reason = streamToFile(opt, file)
            watcher?.cancel()
            val sizeMb = file.length() / 1024 / 1024
            val switch = switchTarget
            switchTarget = null
            log("第 $seg 段结束：${if (switch != null) "画质切换" else reason}，${sizeMb}MB")

            if (file.length() > 200_000) host.seal(file) else file.delete()

            // 健康检查的「反复异常」统计：只有真正的断流/拉流失败才算
            if (switch == null && reason == StopReason.NETWORK_ERROR) health.noteRecordError()

            // 画质切换：不是断流，不占重连次数、不退避，直接换新地址接着录
            if (switch != null) {
                fails = 0
                pendQ = null
                pendCount = 0
                applied = Prefs.recQuality
                current = switch
                patch { it.copy(quality = Quality.zh(switch.quality)) }
                log("录制画质已切换【${Quality.zh(opt.quality)} >> ${Quality.zh(switch.quality)}】，结束当前段并重新开始")
                continue
            }

            // 健康检查判定「录制停滞」：主动断开按停滞处理，不占断流重连次数
            if (healthRestart) {
                healthRestart = false
                fails = 0
                if (!running || !recordWanted) break
                log("健康检查：录制停滞，已断开当前段并重新取地址")
                sleepOrWait(2_000L)
                if (!running || !recordWanted) break
                val hStart = System.currentTimeMillis()
                val rh = Resolvers.resolve(rid)
                RiskControl.finishRound(rid, hStart)
                if (rh.living && rh.streams.isNotEmpty()) {
                    val picked = rh.streams.pickFlvBy(Prefs.recQuality) ?: current
                    current = picked
                    patch { it.copy(quality = Quality.zh(picked.quality), aRouteFailed = false) }
                } else if (rh.retryable) {
                    patch { it.copy(aRouteFailed = true) }
                    log("健康检查重取地址失败：${rh.error}")
                }
                continue
            }

            if (!running) break
            if (!recordWanted) break
            if (reason == StopReason.STOPPED) break
            if (reason == StopReason.SEGMENT_FULL) {
                fails = 0
                continue
            }

            // 断流：必须重新取地址，旧地址的 token 可能已失效
            // 风控暂停期内先等暂停结束再取地址，这段等待不消耗重连次数
            if (!waitRiskGate()) break
            fails++
            if (fails > MAX_RETRY) {
                log("连续重连 $MAX_RETRY 次失败，结束本场")
                break
            }
            val waitMs = minOf(30_000L, 3_000L * fails)
            log("${waitMs / 1000}s 后重新取地址重连")

            val retryManual = AppState.takeStreamUrl(rid)
            if (retryManual != null) {
                current = StreamOption(MANUAL_QUALITY, retryManual, false)
                patch { it.copy(aRouteFailed = false) }
                delay(waitMs)
                continue
            }

            sleepOrWait(waitMs)
            if (!running || !recordWanted) break
            val rStart = System.currentTimeMillis()
            val r = Resolvers.resolve(rid)
            RiskControl.finishRound(rid, rStart)
            if (r.living && r.streams.isNotEmpty()) {
                current = r.streams.pickFlvBy(Prefs.recQuality) ?: r.streams.first()
                patch { it.copy(quality = Quality.zh(current.quality), aRouteFailed = false) }
            } else if (r.retryable) {
                patch { it.copy(aRouteFailed = true) }
                log("取地址失败（$fails/$MAX_RETRY）：${r.error}")
            } else {
                patch { it.copy(aRouteFailed = false) }
                log("已下播，结束本场（${r.error ?: "未开播"}）")
                clearSessionInfo()
                break
            }
        }

        patch { it.copy(sessionDir = null, bytes = 0L, recording = false) }
        logFile = null
        // 这一路录制结束，名额空出来了：让正在排队等录制的房间立刻重试
        host.onRecordSlotFree()
    }

    private suspend fun streamToFile(opt: StreamOption, file: File): StopReason =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(opt.url)
                .header("User-Agent", Resolvers.UA)
                .header("Referer", Resolvers.referer(rid))
                .header("Accept", "*/*")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .get()
                .build()

            val call = Http.mediaClient.newCall(req)
            activeCall = call
            Log.i("LiveMonitor", "[${RoomId.display(rid).replace(" ", "")}] 拉流 ${opt.quality} hls=${opt.isHls} ${opt.url.substringAfter("//").take(70)}")
            var reason = StopReason.NETWORK_ERROR
            // 本段起算点：本场已录时长 = 之前各段的 recAccMs + 这一段写了多久
            val recBase = recAccMs
            val segStart = System.currentTimeMillis()
            segStartAt = segStart
            // 本场已写字节：段开始时先取一次累计值，段内自己加，每秒才推一次界面
            var written = state().bytes

            try {
                call.execute().use { resp ->
                    Log.i("LiveMonitor", "[$rid] 拉流响应 HTTP ${resp.code} ct=${resp.header("Content-Type")}")
                    if (!resp.isSuccessful) {
                        log("拉流失败：HTTP ${resp.code}")
                        return@use
                    }
                    val input = resp.body?.byteStream() ?: return@use

                    cn.zhangheng.livemonitor.record.SegmentWriter(file).use { writer ->
                        val probe = FlvProbe()
                        val buf = ByteArray(BUF_SIZE)
                        var lastSpecAt = System.currentTimeMillis()
                        while (running && recordWanted) {
                            val n = try {
                                input.read(buf)
                            } catch (e: Exception) {
                                // 画质切换是自己 cancel 掉的，别当成断流报错
                                if (switchTarget == null) log("读流中断：${e.javaClass.simpleName}")
                                -1
                            }
                            if (n <= 0) break
                            writer.write(buf, n)
                            probe.feed(buf, n)
                            written += n
                            // 每秒把「已录时长/分辨率/帧率/编码/码率」刷到界面；
                            // 码率口径与 PC 端 FlvStreamRecorder.getBitrate 完全一致：bytes*8/(秒*1024)，单位 kbps
                            val now = System.currentTimeMillis()
                            if (now - lastSpecAt >= 1000) {
                                val elapsed = maxOf(1L, writer.elapsedMs)
                                val kbps = (writer.bytes * 8 / (elapsed / 1000.0 * 1024)).toInt()
                                lastSpecAt = now
                                val spec = probe.snapshot(kbps)
                                val recMs = recBase + (now - segStart).coerceAtLeast(0)
                                val bytesNow = written
                                patch { it.copy(spec = spec, recMs = recMs, bytes = bytesNow) }
                            }
                            if (writer.bytes >= segBytes || writer.elapsedMs >= segMs) {
                                reason = StopReason.SEGMENT_FULL
                                break
                            }
                        }
                        if (!running || !recordWanted) reason = StopReason.STOPPED
                        Log.i("LiveMonitor", "[$rid] 读流结束：已写 ${writer.bytes}B，reason=$reason")
                    }
                }
            } catch (e: Exception) {
                Log.i("LiveMonitor", "[$rid] 拉流异常：${e.javaClass.name}: ${e.message}")
                if (switchTarget != null) {
                    // 画质切换主动断流：既不算断流失败，也不写停止
                } else if (running) {
                    log("拉流异常：${e.message}")
                } else {
                    reason = StopReason.STOPPED
                }
            } finally {
                activeCall = null
                // 本段收尾：把这段真正写流的时间并进本场，断流重连的空档不计
                recAccMs = recBase + (System.currentTimeMillis() - segStart).coerceAtLeast(0)
                val recMs = recAccMs
                patch { it.copy(recMs = recMs) }
            }
            if (switchTarget != null) reason = StopReason.QUALITY_SWITCH
            reason
        }

    private val segBytes: Long get() = Prefs.segMb.toLong() * 1024 * 1024
    private val segMs: Long get() = Prefs.segMin.toLong() * 60_000

    // ---------------------------------------------------------------- 图片 / 缓存

    /** 主播头像只放内存给界面用，不写归档；但缓存一份，下次开始监听/录制立刻有图 */
    private fun loadAvatar(url: String, key: String) {
        if (avatarKey == key && state().avatar != null) return
        avatarKey = key
        avatarJob?.cancel()
        avatarJob = scope.launch(Dispatchers.IO) {
            quietly {
                val bytes = fetchBytes(url) ?: return@quietly
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@quietly
                patch { it.copy(avatar = bmp) }
                RoomCache.saveAvatar(key, bytes)
            }
        }
    }

    /** 直播间封面也放内存，未开录时界面照样有图，和 PC 面板一致 */
    private fun loadCoverImage(url: String, key: String) {
        if (url.isBlank()) return
        if (coverKey == key && state().cover != null) return
        coverKey = key
        coverJob?.cancel()
        coverJob = scope.launch(Dispatchers.IO) {
            quietly {
                val bytes = fetchBytes(url) ?: return@quietly
                // 封面在卡片上是通栏显示，按 720 宽降采样就够清晰，也能压住多房间时的内存
                val bmp = decodeScaled(bytes, 720) ?: return@quietly
                patch { it.copy(cover = bmp) }
            }
        }
    }

    private fun fetchBytes(url: String): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Resolvers.UA)
            .header("Referer", Resolvers.referer(rid))
            .get()
            .build()
        return Http.client.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.bytes() else null
        }
    }

    /** 按目标宽度降采样解码，避免一张 1080×1920 的封面占 8MB 内存 */
    private fun decodeScaled(bytes: ByteArray, targetW: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / (sample * 2) >= targetW) sample *= 2
        val opts2 = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts2)
    }

    /** 封面图落到 <场次目录>/xxx封面.jpg，失败无所谓 */
    private fun downloadCover(url: String, dst: File, nick: String) {
        if (url.isBlank()) return
        scope.launch(Dispatchers.IO) {
            quietly {
                if (dst.exists()) return@quietly
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", Resolvers.UA)
                    .header("Referer", Resolvers.referer(rid))
                    .get()
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body ?: return@use
                    dst.outputStream().use { out -> body.byteStream().copyTo(out) }
                    patch { it.copy(coverPath = dst.absolutePath) }
                    log("封面已保存：${dst.name}")
                }
                if (!dst.exists()) log("封面下载失败（忽略）：$nick")
            }
        }
    }

    /** 开监听/开录制时先把上次缓存的主播名、头像铺上，接口回来再刷新 */
    private fun restoreRoomInfo() {
        if (rid.isBlank()) return
        val nick = Prefs.cachedNick(rid)
        val avatar = RoomCache.avatar(rid)
        patch { it.copy(nick = nick, avatar = avatar) }
    }

    /**
     * 把「最近监听」里这条记录的昵称补成真名。
     * 开播/未开播两条分支都要调：刚加进来的记录最初只有房间号。
     */
    private fun syncRecentNick(rid: String, nick: String) {
        if (nick.isBlank()) return
        if (Prefs.recentRooms().firstOrNull { it.rid == rid }?.nick != nick) {
            Prefs.pushRecent(rid, nick)
        }
    }

    // ---------------------------------------------------------------- 健康检查出口

    /** 健康检查判定「录制停滞」时调用：置位 + 断掉当前拉流，段循环会按停滞重启收尾 */
    private fun restartRecordingByHealth() {
        if (!running || !recordWanted) return
        healthRestart = true
        cancelActiveCall()
    }

    /** 给宿主用的健康告警级别判断（宿主发通知时会再检查一次设置开关） */
    fun healthAlert(level: HealthLevel) = level
}
