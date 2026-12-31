package cn.zhangheng.livemonitor.health

import cn.zhangheng.livemonitor.core.Archive
import cn.zhangheng.livemonitor.core.Prefs
import cn.zhangheng.livemonitor.core.RiskControl
import cn.zhangheng.livemonitor.core.quietly
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 告警级别，与 PC 端 AlertLevel 同三档 */
enum class HealthLevel(val label: String) {
    INFO("提示"),
    WARN("警告"),
    ERROR("严重")
}

/**
 * 房间健康检查，对齐 PC 端 `cn.zhangheng.record.health` 里跟录制/监听有关的那几条规则
 * （弹幕连接检查在安卓版没有对应能力，不搬）。
 *
 * 调度方式和 PC 端一致：一条守护协程按固定粒度（15 秒）跑，各条规则自己掌握判定窗口：
 * - 录制：开了录制却迟迟没起来（启动超时）、录制中体积长时间不增长（停滞，可自动重启）、
 *   单位时间内异常次数超限（反复异常）；
 * - 磁盘：归档盘剩余空间低于阈值（不足 1GB 升级为严重）；
 * - 监听刷新：连续失败达到阈值，或长时间没有一次成功（附最近失败原因），恢复后补一条「已恢复」。
 *
 * 告警出口按安卓的实际情况落地：一律写进「运行日志」，警告/严重再额外发一条无声通知；
 * 同一个 code 在 [Prefs.HEALTH_COOLDOWN_SEC] 内只出一次，避免每轮体检都刷屏（PC 端 notice.cooldownSec 同口径）。
 *
 * 多房间之后这里从 `object` 改成了 `class`：每个 [cn.zhangheng.livemonitor.session.RoomSession]
 * 自己持有一个实例，计数、冷却、快照都各算各的，一个房间的告警不会影响另一个。
 */
class HealthMonitor(
    /** 房间号，拼进告警标题，多房间时一眼看出是哪个房间 */
    private val rid: String,
    private val scope: CoroutineScope,
    /** 会话当前状态，每轮体检/出快照时现取，避免复制一堆字段 */
    private val input: () -> HealthInput,
    /** 写运行日志（会同时进 logcat 和本房间的 xxx监听.log） */
    private val log: (String) -> Unit,
    /** 判定「录制停滞」时调会话去断开重开 */
    private val onRestartRecording: () -> Unit,
    /** 警告/严重时发一条无声通知 */
    private val notifyAlert: (HealthLevel, String, String) -> Unit,
    /** 本房间的监听频率（秒）：每个房间可单独设，用「刷新停滞」的判定阈值随它走 */
    private val pollSec: () -> Int = { Prefs.pollSec }
) {

    /** 体检要用到的几个房间状态，其余（磁盘、设置项）现读 */
    data class HealthInput(
        val living: Boolean,
        val recordWanted: Boolean,
        val recording: Boolean,
        val bytes: Long,
        val nick: String
    )

    /**
     * 界面上的一条检查项，字段对着 PC 端 `index.js` 里 buildHealthView 造出来的 check：
     * name + 一句话短状态（pill 上显示）+ 明细键值对 + 可选的原因说明。
     */
    data class Check(
        val id: String,
        val name: String,
        val icon: String,
        /** ok / warn / error / off，和 PC 端 CSS 的 .is-* 同四档 */
        val level: String,
        val short: String,
        val tip: String,
        val details: List<Pair<String, String>>,
        val reason: String = ""
    )

    /** 健康总览（一个房间里的一份），对齐 PC 端 /alert/status 里 healthRooms 的一条 */
    data class Snapshot(
        val level: String,
        val summary: String,
        val reason: String,
        val checks: List<Check>,
        val checkedAt: Long,
        val living: Boolean,
        val recording: Boolean
    )

    /**
     * 首页卡片健康条、分区标题的健康入口、健康总览弹窗都读这一份快照。
     * 没在监听时为 null（界面显示「未开始监听」而不是停在上一场的结论）。
     */
    private val _snapshot = MutableStateFlow<Snapshot?>(null)
    val snapshot: StateFlow<Snapshot?> = _snapshot.asStateFlow()

    private var job: Job? = null

    // ---------------------------------------------------------------- 监听刷新统计

    private var refreshAttempts = 0
    private var refreshFailures = 0
    private var refreshConsec = 0
    private var refreshFirstAt = 0L
    private var refreshLastOkAt = 0L
    private var refreshLastFailAt = 0L
    private var refreshLastError = ""
    private var refreshAlerted = false

    // ---------------------------------------------------------------- 录制状态

    /** 当前这一段的起算时间，用来识别「换了一路录制」要重建体积基线 */
    private var segStartAt = 0L
    private var segSeen = 0L
    /** 上一次看到的体积，-1 表示还没建立基线 */
    private var lastSize = -1L
    /** 上一次体积增长的时间 */
    private var lastGrowAt = 0L
    private var stallCount = 0
    private var restartCount = 0
    private var lastRestartAt = 0L
    /** 开了录制却一直没起来的起点 */
    private var pendingSince = 0L
    /** 最近录制异常的时间戳（窗口内计数用） */
    private val errorTimes = ArrayDeque<Long>()

    /** 同一 code 的上次告警时间，进程级冷却 */
    private val lastSentAt = HashMap<String, Long>()

    /** 本房间在界面上显示的房间名，告警标题里用它 */
    private fun roomLabel(): String = input().nick.ifBlank { "直播房间" }

    // ---------------------------------------------------------------- 生命周期

    fun start() {
        if (job?.isActive == true) return
        // 界面先拿到一份初始快照，别让健康条空着等第一个 15 秒
        synchronized(this) { _snapshot.value = buildView(System.currentTimeMillis()) }
        job = scope.launch {
            while (currentCoroutineContext().isActive) {
                delay(Prefs.HEALTH_TICK_SEC * 1000L)
                if (!Prefs.healthEnabled) {
                    // 关掉体检也要让界面知道：总览显示「检查未启用」，不要停在上一份结论
                    synchronized(this@HealthMonitor) {
                        _snapshot.value = disabledAt(System.currentTimeMillis())
                    }
                    continue
                }
                // 体检自身出错不能把守护协程搞死
                quietly { tick(System.currentTimeMillis()) }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        synchronized(this) {
            resetSession()
            resetRefresh()
            lastSentAt.clear()
            _snapshot.value = null
        }
    }

    /** 设置页改了健康检查开关后立刻重算一次，不用等下一个体检周期 */
    fun publishNow() {
        synchronized(this) {
            val now = System.currentTimeMillis()
            _snapshot.value = when {
                !Prefs.healthEnabled -> disabledAt(now)
                job?.isActive == true -> buildView(now)
                else -> null
            }
        }
    }

    // ---------------------------------------------------------------- 外部喂数据

    /** 每轮监听探测成功一次（拿到开播/未开播的明确结果都算成功） */
    @Synchronized
    fun noteRefreshOk() {
        val now = System.currentTimeMillis()
        if (refreshAttempts == 0) refreshFirstAt = now
        refreshAttempts++
        refreshConsec = 0
        refreshLastOkAt = now
        refreshLastError = ""
    }

    /** 每轮监听探测失败一次（网络/风控/接口异常这类 retryable） */
    @Synchronized
    fun noteRefreshFail(error: String) {
        val now = System.currentTimeMillis()
        if (refreshAttempts == 0) refreshFirstAt = now
        refreshAttempts++
        refreshFailures++
        refreshConsec++
        refreshLastFailAt = now
        refreshLastError = error
    }

    /** 每一段录制真正开始（换段/换画质/重连都会走），体积基线据此重建 */
    @Synchronized
    fun noteSegmentStart() {
        segStartAt = System.currentTimeMillis()
    }

    /** 一段录制意外结束（断流/拉流失败），用于「反复异常」判定 */
    @Synchronized
    fun noteRecordError() {
        errorTimes.addLast(System.currentTimeMillis())
        while (errorTimes.size > 50) errorTimes.removeFirst()
    }

    // ---------------------------------------------------------------- 体检

    @Synchronized
    private fun tick(now: Long) {
        val living = input().living
        val room = roomLabel()
        if (!living) {
            // 下播/未开播：录制相关的计数清空，下一场重新给 3 次自动重启机会
            resetSession()
            checkRefresh(now, room)
            _snapshot.value = buildView(now)
            return
        }
        checkRecording(now, room)
        checkDisk(now, room)
        checkRefresh(now, room)
        // 判定跑完再出快照，界面看到的结论和告警用的是同一份数据
        _snapshot.value = buildView(now)
    }

    private fun checkRecording(now: Long, room: String) {
        val state = input()
        val wanted = state.recordWanted
        val recording = state.recording
        val timeoutMs = Prefs.HEALTH_STARTUP_TIMEOUT_SEC * 1000L

        // 1. 开了录制却迟迟没起来
        if (wanted && !recording) {
            if (pendingSince <= 0L) pendingSince = now
            if (now - pendingSince > timeoutMs) {
                alert(
                    HealthLevel.WARN, "start-timeout", "录制启动超时 · $room",
                    "已开播且录制开关是打开的，但超过 ${timeoutMs / 1000} 秒没有在录。" +
                        "常见原因：取不到直播流、归档目录不可写；本轮监听会继续按刷新周期重试"
                )
            }
        } else {
            pendingSince = 0L
        }

        // 2. 录制停滞：体积长时间不增长
        if (recording) {
            val size = state.bytes
            if (lastSize < 0 || segSeen != segStartAt) {
                // 新的一路录制：重建基线
                segSeen = segStartAt
                lastSize = size
                lastGrowAt = now
                stallCount = 0
            } else if (size > lastSize + Prefs.HEALTH_STALL_MIN_BYTES) {
                lastSize = size
                lastGrowAt = now
                stallCount = 0
            } else {
                val windowMs = Prefs.HEALTH_STALL_WINDOW_SEC * 1000L
                if (now - lastGrowAt > windowMs) {
                    stallCount++
                    lastGrowAt = now
                    val level = if (stallCount >= 3) HealthLevel.ERROR else HealthLevel.WARN
                    var willRestart = false
                    val note = when {
                        !Prefs.healthAutoRestart -> "未开启自动重启，请手动检查"
                        restartCount >= MAX_RESTART_PER_SESSION ->
                            "本场已自动重启 $restartCount 次，已达上限，等待人工处理"
                        lastRestartAt > 0 && now - lastRestartAt < RESTART_GAP_MS ->
                            "距上次自动重启不足 ${RESTART_GAP_MS / 60000} 分钟，暂不重复重启"
                        else -> {
                            willRestart = true
                            "已触发自动重启录制（本场第 ${restartCount + 1} 次尝试）"
                        }
                    }
                    alert(
                        level, "record-stall", "录制疑似停滞 · $room",
                        "录制文件在 ${windowMs / 1000} 秒内几乎没有增长（当前 ${size / 1024 / 1024}MB），$note"
                    )
                    if (willRestart) {
                        restartCount++
                        lastRestartAt = now
                        quietly { onRestartRecording() }
                    }
                }
            }
        } else {
            lastSize = -1L
            stallCount = 0
        }

        // 3. 反复异常
        val windowMs = Prefs.HEALTH_ERROR_WINDOW_SEC * 1000L
        while (errorTimes.isNotEmpty() && now - errorTimes.first() > windowMs) errorTimes.removeFirst()
        if (errorTimes.size >= Prefs.HEALTH_ERROR_LIMIT) {
            alert(
                HealthLevel.ERROR, "error-loop", "录制反复异常 · $room",
                "最近 ${Prefs.HEALTH_ERROR_WINDOW_SEC} 秒内录制异常 ${errorTimes.size} 次" +
                    "（阈值 ${Prefs.HEALTH_ERROR_LIMIT}），请检查网络与归档目录，必要时停止监听后重开"
            )
        }
    }

    private fun checkDisk(now: Long, room: String) {
        val free = runCatching { Archive.root().usableSpace }.getOrDefault(-1L)
        if (free <= 0L) return
        val threshold = Prefs.HEALTH_DISK_FREE_GB * GB
        if (free < GB) {
            alert(
                HealthLevel.ERROR, "disk-critical", "录制盘空间严重不足 · $room",
                "归档目录剩余 ${free / 1024 / 1024}MB，已不足 1GB，录制很可能随时中断，请立即清理"
            )
        } else if (free < threshold) {
            alert(
                HealthLevel.WARN, "disk-low", "录制盘空间不足 · $room",
                "归档目录剩余 ${free / 1024 / 1024}MB，低于阈值 ${Prefs.HEALTH_DISK_FREE_GB}GB，建议尽快清理"
            )
        }
    }

    private fun checkRefresh(now: Long, room: String) {
        if (refreshAttempts <= 0) return
        val limit = Prefs.HEALTH_REFRESH_FAILURE_LIMIT
        // 至少留出 3 个刷新周期的余量，避免刷新间隔本身较长时把正常节奏误判成超时
        val stallMs = maxOf(Prefs.HEALTH_REFRESH_STALL_SEC, pollSec().toLong() * 3) * 1000L
        val neverOk = refreshLastOkAt <= 0L
        val stalled = if (neverOk) now - refreshFirstAt > stallMs
        else now - refreshLastOkAt > stallMs
        val failing = refreshConsec >= limit || stalled

        if (!failing) {
            if (refreshAlerted) {
                alert(
                    HealthLevel.INFO, "listen-refresh-recovered", "监听刷新已恢复 · $room",
                    "当前连续失败次数已低于阈值，最近一次失败原因：" + refreshLastError.ifBlank { "-" }
                )
                refreshAlerted = false
            }
            return
        }

        val level = if (neverOk || refreshConsec >= limit * 2) HealthLevel.ERROR else HealthLevel.WARN
        val trigger = when {
            stalled && neverOk -> "本轮监听开始后一次都没有刷新成功"
            stalled -> "已有超过 ${stallMs / 1000} 秒没有一次刷新成功"
            else -> "连续刷新失败 $refreshConsec 次（阈值 $limit 次）"
        }
        alert(
            level, "listen-refresh", "监听刷新异常 · $room",
            "$trigger，累计尝试 $refreshAttempts 次、失败 $refreshFailures 次，" +
                "最近成功：" + if (neverOk) "本轮监听内还没有成功过" else timeText(refreshLastOkAt) +
                "，最近失败原因：" + refreshLastError.ifBlank { "-" }
        )
        refreshAlerted = true
    }

    // ---------------------------------------------------------------- 界面快照

    /**
     * 按当前计数拼出一份总览。判定口径和上面的 checkXxx 完全一致（同一批字段、同一套阈值），
     * 所以「总览显示正常但日志在报异常」这种情况不会出现。
     */
    private fun buildView(now: Long): Snapshot {
        val state = input()
        val living = state.living
        val recording = state.recording
        val wanted = state.recordWanted
        val limit = Prefs.HEALTH_REFRESH_FAILURE_LIMIT
        val errWindowMs = Prefs.HEALTH_ERROR_WINDOW_SEC * 1000L
        val errs = errorTimes.count { now - it <= errWindowMs }
        val startupTimeout = wanted && !recording && pendingSince > 0L &&
            now - pendingSince > Prefs.HEALTH_STARTUP_TIMEOUT_SEC * 1000L

        // ---------- 录制 ----------
        val recordLevel = when {
            !living -> "off"
            errs >= limit || stallCount >= 3 -> "error"
            stallCount > 0 || startupTimeout -> "warn"
            else -> "ok"
        }
        val recordShort = when {
            errs >= limit -> "异常 $errs 次"
            stallCount > 0 -> "停滞 $stallCount 次"
            startupTimeout -> "启动超时"
            !living -> "未开播"
            !recording -> "未录制"
            else -> "正常"
        }
        val recordTip = when {
            !living -> "主播未开播，没有录制可检查"
            errs >= limit -> "最近 ${Prefs.HEALTH_ERROR_WINDOW_SEC} 秒内录制异常 $errs 次（阈值 $limit）"
            stallCount > 0 -> "检测到录制停滞 $stallCount 次" +
                if (restartCount > 0) "，已自动重启 $restartCount 次" else ""
            startupTimeout -> "开了录制但超过 ${Prefs.HEALTH_STARTUP_TIMEOUT_SEC} 秒还没起来"
            !recording -> "录制开关未开启，只监听不录制"
            else -> "录制状态正常" + if (restartCount > 0) "，本场自动重启 $restartCount 次" else ""
        }
        val record = Check(
            id = "record",
            name = "录制",
            icon = "▣",
            level = recordLevel,
            short = recordShort,
            tip = recordTip,
            details = listOf(
                "当前状态" to when {
                    recording -> "录制中"
                    wanted -> "等待开播"
                    else -> "未录制"
                },
                "录制文件" to "${state.bytes / 1024 / 1024} MB",
                "录制停滞" to "$stallCount 次",
                "自动重启" to "$restartCount 次",
                "最近异常" to "$errs 次 / ${Prefs.HEALTH_ERROR_WINDOW_SEC} 秒（阈值 $limit）"
            ),
            reason = if (recordLevel == "error") {
                "录制在窗口内反复中断，建议检查网络与归档目录，必要时停止监听后重开"
            } else {
                ""
            }
        )

        // ---------- 监听刷新 ----------
        val neverOk = refreshLastOkAt <= 0L
        // 至少留 3 个刷新周期余量，和 checkRefresh 的判定保持一致
        val stallMs = maxOf(Prefs.HEALTH_REFRESH_STALL_SEC, pollSec().toLong() * 3) * 1000L
        val stalled = when {
            refreshAttempts <= 0 -> false
            neverOk -> now - refreshFirstAt > stallMs
            else -> now - refreshLastOkAt > stallMs
        }
        val failing = refreshConsec >= limit || stalled
        val refreshLevel = when {
            refreshAttempts <= 0 -> "off"
            failing -> if (neverOk || refreshConsec >= limit * 2) "error" else "warn"
            refreshConsec > 0 -> "warn"
            else -> "ok"
        }
        val refreshShort = when {
            refreshAttempts <= 0 -> "无数据"
            failing && neverOk -> "一直没成功"
            failing && stalled -> "超时未刷新"
            refreshConsec > 0 -> "失败 $refreshConsec 次"
            else -> "正常"
        }
        val refreshDetails = ArrayList<Pair<String, String>>(6)
        refreshDetails += "本场尝试" to "$refreshAttempts 次"
        refreshDetails += "累计失败" to "$refreshFailures 次"
        refreshDetails += "连续失败" to "$refreshConsec 次（阈值 $limit）"
        refreshDetails += "最近成功" to if (neverOk) "本场暂无" else timeText(refreshLastOkAt)
        if (refreshLastFailAt > 0L) refreshDetails += "最近失败" to timeText(refreshLastFailAt)
        val refresh = Check(
            id = "refresh",
            name = "刷新",
            icon = "↻",
            level = refreshLevel,
            short = refreshShort,
            tip = when {
                refreshAttempts <= 0 -> "本场还没有跑过监听刷新"
                failing || refreshConsec > 0 -> "监听刷新异常：" + refreshLastError.ifBlank { "原因未知" }
                neverOk -> "监听刷新正常"
                else -> "监听刷新正常，最近一次成功在 ${timeText(refreshLastOkAt)}"
            },
            details = refreshDetails,
            reason = if (refreshConsec > 0 || failing) refreshLastError else ""
        )

        val checks = listOf(record, riskCheck(), diskCheck(), refresh)
        val weight = mapOf("off" to 0, "ok" to 1, "warn" to 2, "error" to 3)
        val level = checks.maxByOrNull { weight[it.level] ?: 0 }?.level ?: "off"
        val warnCount = checks.count { it.level == "warn" }
        val errorCount = checks.count { it.level == "error" }
        val summary = when {
            errorCount > 0 -> "$errorCount 项异常"
            warnCount > 0 -> "$warnCount 项需关注"
            level == "off" -> "等待体检"
            !living -> "等待开播"
            else -> "运行正常"
        }
        // 总览正文只留一句原因，和 PC 端一样挑最能解释问题的那条
        val reason = checks.firstOrNull { it.reason.isNotBlank() }
            ?.let { "${it.name}：${it.reason}" }
            .orEmpty()
        return Snapshot(level, summary, reason, checks, now, living, recording)
    }

    /**
     * 风控：平台连续返回验证码页 / HTTP 拦截 / 空内容时的自动退避状态。
     * 数据直接读 [RiskControl]（全进程一份），这里只负责展示口径，
     * 和卡片上的「风控暂停」读的是同一个数，不会出现「界面在暂停、总览说正常」。
     */
    private fun riskCheck(): Check {
        val st = RiskControl.stateOf(rid)
        val paused = st.paused && st.remainSec > 0
        val level = when {
            paused -> "warn"
            st.hits > 0 -> "warn"
            refreshAttempts <= 0 -> "off"
            else -> "ok"
        }
        val short = when {
            paused -> "暂停 ${st.remainSec}s"
            st.hits > 0 -> "命中 ${st.hits} 次"
            refreshAttempts <= 0 -> "无数据"
            else -> "正常"
        }
        val tip = when {
            paused -> "平台连续拦截（${st.reason.ifBlank { "未知" }}），已暂停本房间刷新 ${st.remainSec} 秒：" +
                "暂停期内不再请求接口，录制中的流不受影响"
            st.hits > 0 -> "本房间累计被风控命中 ${st.hits} 次，" +
                "最近一次在 ${timeText(st.lastHitAt)}（${st.reason.ifBlank { "未知" }}）"
            refreshAttempts <= 0 -> "本场还没有跑过监听刷新"
            else -> "最近没有被平台风控拦截"
        }
        val details = listOf(
            "当前状态" to if (paused) "暂停中（剩余 ${st.remainSec} 秒）" else "正常",
            "累计命中" to "${st.hits} 次",
            "连续权重" to "${st.consecutive} / 3",
            "累计暂停" to "${st.strikes} 次",
            "最近命中" to if (st.lastHitAt > 0) timeText(st.lastHitAt) else "-",
            "平台窗口" to RiskControl.summary()
        )
        return Check(
            id = "risk",
            name = "风控",
            icon = "⚠",
            level = level,
            short = short,
            tip = tip,
            details = details,
            reason = if (paused) {
                "平台连续拦截（${st.reason}），暂停刷新 ${st.remainSec} 秒后自动恢复"
            } else {
                ""
            }
        )
    }

    /**
     * 磁盘：归档盘剩余空间。和 [checkDisk] 用同一个阈值（低于 1GB 判严重、低于设置值判需关注），
     * 只是这里把数字摊开给人看，告警那条仍然按冷却发。
     */
    private fun diskCheck(): Check {
        val free = runCatching { Archive.root().usableSpace }.getOrDefault(-1L)
        val thresholdGb = Prefs.HEALTH_DISK_FREE_GB
        val freeMb = if (free > 0L) free / 1024 / 1024 else 0L
        val level = when {
            free <= 0L -> "off"
            free < GB -> "error"
            free < thresholdGb * GB -> "warn"
            else -> "ok"
        }
        val short = when {
            level == "off" -> "未知"
            free < GB -> "仅剩 ${freeMb}MB"
            free < thresholdGb * GB -> "剩 ${freeMb}MB"
            else -> "剩 ${free / GB}GB"
        }
        val tip = when (level) {
            "off" -> "读不到归档目录的剩余空间"
            "error" -> "归档目录只剩 ${freeMb}MB（不足 1GB），录制随时可能中断，请立即清理"
            "warn" -> "归档目录只剩 ${freeMb}MB，低于设置里的 ${thresholdGb}GB 阈值，建议清理"
            else -> "归档目录剩余 ${free / GB}GB，足够继续录制"
        }
        return Check(
            id = "disk",
            name = "磁盘",
            icon = "▤",
            level = level,
            short = short,
            tip = tip,
            details = listOf(
                "归档目录" to runCatching { Archive.root().absolutePath }.getOrDefault("-"),
                "剩余空间" to when {
                    free <= 0L -> "未知"
                    free < GB -> "${freeMb}MB"
                    else -> "${free / GB}GB"
                },
                "告警阈值" to "${thresholdGb}GB（不足 1GB 判严重）"
            ),
            reason = if (level == "error" || level == "warn") tip else ""
        )
    }

    /** 总开关关掉时的快照：四项都是「未启用」 */
    private fun disabledAt(now: Long): Snapshot {
        val state = input()
        val off = { id: String, name: String, icon: String ->
            Check(id, name, icon, "off", "未启用", "健康检查总开关没打开", emptyList())
        }
        return Snapshot(
            level = "off",
            summary = "检查未启用",
            reason = "",
            checks = listOf(
                off("record", "录制", "▣"), off("risk", "风控", "⚠"),
                off("disk", "磁盘", "▤"), off("refresh", "刷新", "↻")
            ),
            checkedAt = now,
            living = state.living,
            recording = state.recording
        )
    }

    // ---------------------------------------------------------------- 出口

    private fun alert(level: HealthLevel, code: String, title: String, detail: String) {
        val now = System.currentTimeMillis()
        val last = lastSentAt[code] ?: 0L
        if (last > 0L && now - last < Prefs.HEALTH_COOLDOWN_SEC * 1000L) return
        lastSentAt[code] = now
        log("【健康检查·${level.label}】$title：$detail")
        // 提示级（比如恢复通知）只进日志，不打扰通知栏
        if (level != HealthLevel.INFO) quietly { notifyAlert(level, title, detail) }
    }

    /** 日志里用的短时间格式 */
    private fun timeText(ms: Long): String =
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(ms))

    private fun resetSession() {
        segStartAt = 0L
        segSeen = 0L
        lastSize = -1L
        lastGrowAt = 0L
        stallCount = 0
        restartCount = 0
        lastRestartAt = 0L
        pendingSince = 0L
        errorTimes.clear()
    }

    private fun resetRefresh() {
        refreshAttempts = 0
        refreshFailures = 0
        refreshConsec = 0
        refreshFirstAt = 0L
        refreshLastOkAt = 0L
        refreshLastFailAt = 0L
        refreshLastError = ""
        refreshAlerted = false
    }

    companion object {
        private const val GB = 1024L * 1024 * 1024
        /** 一场直播内最多自动重启几次录制 */
        private const val MAX_RESTART_PER_SESSION = 3
        /** 两次自动重启之间至少隔多久 */
        private const val RESTART_GAP_MS = 5 * 60 * 1000L
    }
}
