package cn.zhangheng.livemonitor.core

/**
 * 平台风控命中的统计与自动退避，口径对齐 PC 端 `cn.zhangheng.record.health.RiskControlMonitor`。
 *
 * 两级收敛，两级都**不看单位时间内的绝对次数**——每个房间的 [RoomState.pollSec] 可以不一样，
 * 同一个「每分钟 N 次」对 30 秒一轮和 3 分钟一轮的房间完全是两回事：
 *
 * 1. **房间级：连续被拦**——按「连续多少轮刷新被风控命中」累计权重（验证码 2 分，空内容 /
 *    HTTP 拦截 / 风控文案各 1 分），满 [ROOM_STREAK_LIMIT] 分就暂停这个房间刷新
 *    [ROOM_COOL_BASE_MS]（再犯翻倍，上限 [ROOM_COOL_MAX_MS]）；任意一轮没被拦就清零。
 * 2. **全局：拦截比例**——保留最近 [WINDOW] 轮刷新的命中记录，样本够 [SAMPLE_MIN] 时
 *    命中率 ≥ [BLOCK_RATIO] 就把所有房间的间隔乘 [SLOWDOWN_FACTOR]（抖音只有一个平台，
 *    等价于 PC 的平台级降频），持续 [SLOWDOWN_MS]。
 *
 * 暂停期内**不再向平台发请求**，但录制中的流与已经建立的拉流连接不受影响；
 * 告警走 [notify]（由 MonitorService 注入，复用健康检查那条静音通知渠道）。
 */
object RiskControl {

    /** 命中类型；[weight] 是房间级「连续被拦」的累计权重 */
    enum class Kind(val label: String, val weight: Int) {
        CAPTCHA("验证码页", 2),
        EMPTY_BODY("空内容", 1),
        HTTP_BLOCKED("HTTP拦截", 1),
        RISK_TEXT("风控文案", 1)
    }

    // ---------------------------------------------------------------- 房间级：连续被拦

    /** 连续被拦的累计权重达到这个值就暂停该房间（验证码算 2，其余算 1） */
    private const val ROOM_STREAK_LIMIT = 3
    private const val ROOM_COOL_BASE_MS = 5 * 60_000L
    private const val ROOM_COOL_MAX_MS = 20 * 60_000L
    /** 房间长时间没再犯，暂停次数与连续分清零 */
    private const val ROOM_STRIKE_RESET_MS = 30 * 60_000L
    /**
     * 同一房间同一类型的去重窗口：一次页面抓取会被多处判定（HTTP 码、源码解析、接口兜底），
     * 这些都属于「同一次命中」，不能各记一笔把连续分刷满。
     */
    private const val DEDUP_MS = 3_000L

    // ---------------------------------------------------------------- 全局：拦截比例

    private const val WINDOW = 40
    private const val SAMPLE_MIN = 12
    private const val BLOCK_RATIO = 0.5
    private const val SLOWDOWN_MS = 5 * 60_000L
    private const val SLOWDOWN_FACTOR = 2.0

    /** 告警出口：MonitorService 注入，参数是 (标题, 正文) */
    @Volatile
    var notify: ((String, String) -> Unit)? = null

    /** 门禁结果：skip=true 表示这一轮别发请求 */
    data class Gate(val skip: Boolean, val remainSec: Long, val reason: String) {
        companion object {
            val OK = Gate(false, 0L, "")
        }
    }

    /** 一个房间当前的风控状态，界面和健康检查都读它 */
    data class RiskState(
        val paused: Boolean = false,
        val remainSec: Long = 0L,
        val untilMs: Long = 0L,
        val reason: String = "",
        /** 累计被暂停次数（再犯会按翻倍时长处理） */
        val strikes: Int = 0,
        /** 当前连续被拦的累计权重 */
        val consecutive: Int = 0,
        /** 累计命中次数（含暂停期外的单次命中） */
        val hits: Int = 0,
        val lastHitAt: Long = 0L
    )

    private class RoomCool {
        var until = 0L
        var lastHitAt = 0L
        var strikes = 0
        var streakHits = 0
        var consecutive = 0
        var reason = ""
        var alerted = false
        var hits = 0
    }

    private val lock = Any()
    private val cools = HashMap<String, RoomCool>()
    /** 房间最近一次命中的时间，由 [finishRound] 判断「这一轮是否被拦」 */
    private val roomLastHit = HashMap<String, Long>()
    /** rid|kind -> 上次计数时间，用于同一次命中的去重 */
    private val lastHit = HashMap<String, Long>()
    /** 全局滑动窗口：true = 这一轮被拦 */
    private val window = ArrayDeque<Boolean>()
    private var slowdownUntil = 0L
    private var slowdownAlerted = false
    private var slowdownSampled = 0

    // ---------------------------------------------------------------- 记一次命中

    /**
     * 记一次风控命中。命中点尽量少而准：平台明确返回验证码 / 空内容 / 403 / 429 / 风控文案的地方。
     *
     * @return 是否刚进入暂停（调用方可以据此在卡片上立刻改状态）
     */
    fun record(rid: String, kind: Kind, detail: String): Boolean {
        if (rid.isBlank()) return false
        val now = System.currentTimeMillis()
        var paused = false
        var coolMs = 0L
        var hits = 0
        synchronized(lock) {
            val key = "$rid|${kind.name}"
            val last = lastHit[key]
            if (last != null && now - last < DEDUP_MS) return false
            lastHit[key] = now

            roomLastHit[rid] = now
            val cool = cools.getOrPut(rid) { RoomCool() }
            cool.lastHitAt = now
            cool.hits++
            hits = cool.hits
            // 暂停中不再累加，恢复后重新从 0 计
            if (cool.until <= now) {
                cool.consecutive += kind.weight
                if (cool.consecutive >= ROOM_STREAK_LIMIT) {
                    coolMs = strike(cool, now, kind)
                    paused = coolMs > 0
                }
            }
        }
        // 日志由调用方写（会话里有本房间的 监听.log），这里只负责数值与告警
        if (paused) {
            alert(
                "直播间被风控暂停 · ${RoomId.display(rid)}",
                "直播间 ${RoomId.display(rid)} 连续被平台风控拦截（最近一次：${kind.label}），" +
                    "已暂停该房间的刷新 ${coolMs / 60_000} 分钟。\n" +
                    "判定口径是「连续被拦」而不是单位时间次数，和本房间的刷新频率无关；" +
                    "暂停结束后只要有一轮正常就会清零重新计。\n" +
                    "暂停期内不再向平台发请求，录制中的流不受影响。\n" +
                    "当前统计：${summary()}\n" +
                    "建议：恢复后如果立刻又被拦，说明出口 IP 或游客身份被盯上了，" +
                    "可把这个房间的刷新频率调大，或先停掉几个房间。"
            )
        }
        if (detail.isNotBlank()) {
            AppState.logRoom(rid, msg = "风控命中：${kind.label}（第 $hits 次）｜$detail")
        }
        return paused
    }

    /**
     * 一轮刷新结束时调用（被 [gate] 跳过的轮次不要调）。
     * 用「本轮开始时间」判断这一轮有没有命中过：没命中就清掉连续分，并给全局窗口记一次成功。
     */
    fun finishRound(rid: String, roundStartMs: Long) {
        if (rid.isBlank()) return
        var slowdown = false
        var ratio = 0.0
        var samples = 0
        synchronized(lock) {
            val hit = roomLastHit[rid] ?: 0L
            // 严格大于：命中与 roundStart 落在同一毫秒时按「不在本轮」算，
            // 宁可少记一次拦截，也不要凭空续上连续分
            val blocked = hit > roundStartMs
            window.addLast(blocked)
            while (window.size > WINDOW) window.removeFirst()
            if (!blocked) {
                cools[rid]?.consecutive = 0
            }
            val now = System.currentTimeMillis()
            if (now >= slowdownUntil && window.size >= SAMPLE_MIN) {
                val r = window.count { it }.toDouble() / window.size
                if (r >= BLOCK_RATIO) {
                    slowdownUntil = now + SLOWDOWN_MS
                    slowdownAlerted = true
                    slowdownSampled = window.size
                    slowdown = true
                    ratio = r
                    samples = window.size
                }
            }
        }
        if (slowdown) {
            alert(
                "平台风控命中率过高，已自动降频",
                "最近 $samples 轮刷新中有 ${Math.round(ratio * samples)} 轮被风控拦截（${Math.round(ratio * 100)}%），" +
                    "已把所有房间的刷新间隔放慢到 ${SLOWDOWN_FACTOR.toInt()} 倍，持续 ${SLOWDOWN_MS / 60_000} 分钟。\n" +
                    "判定用的是拦截比例，各房间频率不一致也不会被快房间带偏。\n" +
                    "当前统计：${summary()}\n" +
                    "建议：这通常不是单个房间的问题，而是出口 IP 被盯上了，必要时先减少同时监听的房间数。"
            )
        }
    }

    /** 这一轮是否应该跳过请求；暂停刚结束时会顺手发一条「已恢复」提示 */
    fun gate(rid: String): Gate {
        if (rid.isBlank()) return Gate.OK
        val now = System.currentTimeMillis()
        var result = Gate.OK
        var recoveredStrikes = -1
        synchronized(lock) {
            val cool = cools[rid]
            if (cool == null) return@synchronized
            if (cool.until <= now) {
                if (now - cool.lastHitAt >= ROOM_STRIKE_RESET_MS) cool.strikes = 0
                if (cool.alerted) {
                    cool.alerted = false
                    recoveredStrikes = cool.strikes
                }
            } else {
                result = Gate(true, (cool.until - now + 999) / 1000, cool.reason)
            }
        }
        if (recoveredStrikes >= 0) {
            alert(
                "直播间风控暂停结束 · ${RoomId.display(rid)}",
                "直播间 $rid 的风控暂停已结束，恢复按正常间隔刷新。\n" +
                    "累计暂停次数：$recoveredStrikes 次（再次被拦会按翻倍时长处理）。\n" +
                    "当前统计：${summary()}"
            )
        }
        return result
    }

    /** 全局降频倍率：最近刷新里拦截比例过高时放慢（只在降频期内生效） */
    fun slowdownFactor(): Double {
        val now = System.currentTimeMillis()
        var recovered = false
        val factor: Double
        synchronized(lock) {
            factor = if (now < slowdownUntil) SLOWDOWN_FACTOR else 1.0
            if (now >= slowdownUntil && slowdownAlerted) {
                slowdownAlerted = false
                recovered = true
            }
        }
        if (recovered) {
            alert(
                "平台风控降频结束",
                "最近刷新的拦截比例已回落，所有房间恢复原刷新间隔。\n当前统计：${summary()}"
            )
        }
        return factor
    }

    /** 界面/健康检查用：某个房间当前的风控状态（只读，不会改变任何状态、也不发告警） */
    fun stateOf(rid: String): RiskState {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val cool = cools[rid] ?: return RiskState()
            val remain = cool.until - now
            return RiskState(
                paused = remain > 0,
                remainSec = if (remain > 0) (remain + 999) / 1000 else 0,
                untilMs = cool.until,
                reason = cool.reason,
                strikes = cool.strikes,
                consecutive = cool.consecutive,
                hits = cool.hits,
                lastHitAt = cool.lastHitAt
            )
        }
    }

    /** 房间被移除时忘掉它的状态，别让统计表一直涨 */
    fun forget(rid: String) {
        synchronized(lock) {
            cools.remove(rid)
            roomLastHit.remove(rid)
            lastHit.keys.removeAll { it.startsWith("$rid|") }
        }
    }

    /** 汇总，日志/健康总览/告警正文用 */
    fun summary(): String {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val windowText = if (window.isEmpty()) {
                "最近刷新：无样本"
            } else {
                "最近 ${window.size} 轮刷新中 ${window.count { it }} 轮被拦"
            }
            val slowed = if (now < slowdownUntil) {
                "，降频中（剩余 ${(slowdownUntil - now + 999) / 1000} 秒，间隔 ×${SLOWDOWN_FACTOR.toInt()}）"
            } else {
                ""
            }
            val paused = cools.filterValues { it.until > now }.map { (rid, cool) ->
                "${RoomId.display(rid)}（${(cool.until - now + 999) / 1000} 秒，${cool.reason}）"
            }
            return buildString {
                append(windowText)
                append(slowed)
                if (paused.isNotEmpty()) append("，暂停房间：").append(paused.joinToString("、"))
            }
        }
    }

    /** 全局是否处在降频期（健康总览用） */
    fun slowingDown(): Boolean = System.currentTimeMillis() < slowdownUntil

    fun slowdownRemainSec(): Long {
        val remain = slowdownUntil - System.currentTimeMillis()
        return if (remain > 0) (remain + 999) / 1000 else 0
    }

    // ---------------------------------------------------------------- 内部

    /** 进入暂停（调用方已持锁）。返回本次暂停时长，0 表示已经在暂停中 */
    private fun strike(cool: RoomCool, now: Long, kind: Kind): Long {
        cool.lastHitAt = now
        if (cool.until > now) {
            // 已经暂停中，不重复叠加时长，只更新原因
            cool.reason = kind.label
            return 0L
        }
        cool.streakHits = cool.consecutive
        cool.consecutive = 0
        cool.strikes++
        var coolMs = ROOM_COOL_BASE_MS shl minOf(cool.strikes - 1, 2)
        if (coolMs > ROOM_COOL_MAX_MS) coolMs = ROOM_COOL_MAX_MS
        cool.until = now + coolMs
        cool.reason = kind.label
        cool.alerted = true
        return coolMs
    }

    /** 统一出口：告警失败绝不能影响采集主流程 */
    private fun alert(title: String, detail: String) {
        val fn = notify ?: return
        try {
            fn(title, detail)
        } catch (e: Exception) {
            AppState.log("风控告警没发出去：${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
