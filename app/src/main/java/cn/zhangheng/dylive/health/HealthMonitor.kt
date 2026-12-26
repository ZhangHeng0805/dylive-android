package cn.zhangheng.dylive.health

import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Archive
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.core.quietly
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
 */
object HealthMonitor {

    private const val GB = 1024L * 1024 * 1024
    /** 一场直播内最多自动重启几次录制 */
    private const val MAX_RESTART_PER_SESSION = 3
    /** 两次自动重启之间至少隔多久 */
    private const val RESTART_GAP_MS = 5 * 60 * 1000L

    private var job: Job? = null
    private var onRestart: () -> Unit = {}
    private var notifier: (HealthLevel, String, String) -> Unit = { _, _, _ -> }

    // ---------------------------------------------------------------- 监听刷新统计

    private var refreshAttempts = 0
    private var refreshFailures = 0
    private var refreshConsec = 0
    private var refreshFirstAt = 0L
    private var refreshLastOkAt = 0L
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

    // ---------------------------------------------------------------- 生命周期

    fun start(
        scope: CoroutineScope,
        onRestartRecording: () -> Unit,
        notify: (HealthLevel, String, String) -> Unit
    ) {
        onRestart = onRestartRecording
        notifier = notify
        if (job?.isActive == true) return
        job = scope.launch {
            while (currentCoroutineContext().isActive) {
                delay(Prefs.HEALTH_TICK_SEC * 1000L)
                if (!Prefs.healthEnabled) continue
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
        val living = AppState.living.value
        val room = AppState.nickName.value.ifBlank { "直播房间" }
        if (!living) {
            // 下播/未开播：录制相关的计数清空，下一场重新给 3 次自动重启机会
            resetSession()
            checkRefresh(now, room)
            return
        }
        checkRecording(now, room)
        checkDisk(now, room)
        checkRefresh(now, room)
    }

    private fun checkRecording(now: Long, room: String) {
        val wanted = AppState.recordWanted.value
        val recording = AppState.recording.value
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
            val size = AppState.bytes.value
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
                        quietly { onRestart() }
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
        val stallMs = maxOf(Prefs.HEALTH_REFRESH_STALL_SEC, Prefs.pollSec.toLong() * 3) * 1000L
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

    // ---------------------------------------------------------------- 出口

    private fun alert(level: HealthLevel, code: String, title: String, detail: String) {
        val now = System.currentTimeMillis()
        val last = lastSentAt[code] ?: 0L
        if (last > 0L && now - last < Prefs.HEALTH_COOLDOWN_SEC * 1000L) return
        lastSentAt[code] = now
        AppState.log("【健康检查·${level.label}】$title：$detail")
        // 提示级（比如恢复通知）只进日志，不打扰通知栏
        if (level != HealthLevel.INFO) quietly { notifier(level, title, detail) }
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
        refreshLastError = ""
        refreshAlerted = false
    }
}
