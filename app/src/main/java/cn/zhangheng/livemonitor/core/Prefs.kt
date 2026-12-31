package cn.zhangheng.livemonitor.core

import android.content.Context
import cn.zhangheng.livemonitor.App
import org.json.JSONArray
import org.json.JSONObject

object Prefs {

    private val sp by lazy { App.ctx().getSharedPreferences("livemonitor", Context.MODE_PRIVATE) }

    /** 抖音直播间号，即 live.douyin.com/ 后面那串数字 */
    var webRid: String
        get() = sp.getString("web_rid", "") ?: ""
        set(v) = sp.edit().putString("web_rid", v.trim()).apply()

    /** 未开播时的轮询间隔（秒），30～3600，改完下一轮等待就用新值 */
    var pollSec: Int
        get() = sp.getInt("poll_sec", DEFAULT_POLL_SEC).coerceIn(POLL_MIN, POLL_MAX)
        set(v) {
            val s = v.coerceIn(POLL_MIN, POLL_MAX)
            sp.edit().putInt("poll_sec", s).apply()
            AppState.pollSec.value = s
        }

    /** 探测间隔允许范围（秒） */
    const val POLL_MIN = 30
    const val POLL_MAX = 3600
    const val DEFAULT_POLL_SEC = 60

    /** 录制中短暂等待（秒） */
    var idleSec: Int
        get() = sp.getInt("idle_sec", 30)
        set(v) = sp.edit().putInt("idle_sec", v).apply()

    fun pollDelay(): Long = pollSec * 1000L

    fun idleDelay(): Long = idleSec * 1000L

    /** SAF 授权过的目录（一般是 Download），拿到后才能一键用文件管理器打开录像目录 */
    var archiveTreeUri: String
        get() = sp.getString("archive_tree", "") ?: ""
        set(v) = sp.edit().putString("archive_tree", v).apply()

    /** 纯享播放上次选的清晰度档位代码（FULL_HD1/HD1/…），下次进来沿用 */
    var playQuality: String
        get() = sp.getString("play_quality", "") ?: ""
        set(v) = sp.edit().putString("play_quality", v).apply()

    // ------------------------------------------------------------ 录制分段
    // 两条上限任一到点就自动封片换新文件，录制不中断；改完从下一段开始生效

    /** 单段最长时长（分钟），最小 1 分钟、上限不设 */
    var segMin: Int
        get() = sp.getInt("seg_min", DEFAULT_SEG_MIN).coerceAtLeast(SEG_MIN_FLOOR)
        set(v) = sp.edit().putInt("seg_min", v.coerceAtLeast(SEG_MIN_FLOOR)).apply()

    /** 单段最大体积（MB），最小 1MB、上限不设 */
    var segMb: Int
        get() = sp.getInt("seg_mb", DEFAULT_SEG_MB).coerceAtLeast(SEG_MB_FLOOR)
        set(v) = sp.edit().putInt("seg_mb", v.coerceAtLeast(SEG_MB_FLOOR)).apply()

    const val DEFAULT_SEG_MIN = 60
    const val DEFAULT_SEG_MB = 900

    /** 分段取值下限，上限不设（填多少用多少） */
    const val SEG_MIN_FLOOR = 1
    const val SEG_MB_FLOOR = 1

    /** 录制画质档位：HIGH/MIDDLE/LOW，对应 PC 端 record.quality，默认「最高」 */
    var recQuality: String
        get() = sp.getString("record_quality", RecQuality.HIGH.key) ?: RecQuality.HIGH.key
        set(v) = sp.edit().putString("record_quality", v).apply()

    /**
     * 画质切换确认次数：候选档位连续这么多个监听周期都一致才真切，
     * 与 PC 端 QUALITY_SWITCH_CONFIRM_COUNT 一致；设置页的说明文字也用这个数。
     */
    const val REC_QUALITY_CONFIRM = 3

    // ------------------------------------------------------------ 开播 / 下播提醒

    /** 开播自动录制：监听中检测到开播就直接开录，不用手动点 */
    var autoRecord: Boolean
        get() = sp.getBoolean("auto_record", false)
        set(v) = sp.edit().putBoolean("auto_record", v).apply()

    /** 循环监听：本场下播后继续守着等下一场（默认开，与 PC 端 record.isLoop=true 一致） */
    var loopListen: Boolean
        get() = sp.getBoolean("loop_listen", true)
        set(v) = sp.edit().putBoolean("loop_listen", v).apply()

    // ------------------------------------------------------------ 每个房间独立的三项监听设置
    // 监听频率 / 循环监听 / 开播自动录制都按房间存：没单独设过的房间回退到上面的全局默认值，
    // 这样老用户升级上来行为不变，又能在单个房间上单独调。

    fun pollSecOf(rid: String): Int =
        sp.getInt("poll_$rid", pollSec).coerceIn(POLL_MIN, POLL_MAX)

    fun setPollSecOf(rid: String, sec: Int) {
        sp.edit().putInt("poll_$rid", sec.coerceIn(POLL_MIN, POLL_MAX)).apply()
    }

    fun loopOf(rid: String): Boolean = sp.getBoolean("loop_$rid", loopListen)

    fun setLoopOf(rid: String, on: Boolean) {
        sp.edit().putBoolean("loop_$rid", on).apply()
    }

    fun autoRecordOf(rid: String): Boolean = sp.getBoolean("auto_$rid", autoRecord)

    fun setAutoRecordOf(rid: String, on: Boolean) {
        sp.edit().putBoolean("auto_$rid", on).apply()
    }

    // ------------------------------------------------------------ 多房间上限（设置页隐藏区）
    // 上限不进大厅可见设置：普通用户一次只盯一两个房间，调这个只会把自己坑到卡顿。

    /** 同时监听的房间数上限 */
    var maxRooms: Int
        get() = sp.getInt("max_rooms", MAX_ROOMS_DEFAULT).coerceIn(1, MAX_ROOMS_CAP)
        set(v) = sp.edit().putInt("max_rooms", v.coerceIn(1, MAX_ROOMS_CAP)).apply()

    /** 同时录制的路数上限，不超过监听上限 */
    var maxRec: Int
        get() = sp.getInt("max_rec", MAX_REC_DEFAULT).coerceIn(1, maxRooms)
        set(v) = sp.edit().putInt("max_rec", v.coerceIn(1, maxRooms)).apply()

    const val MAX_ROOMS_DEFAULT = 3
    const val MAX_ROOMS_CAP = 5
    const val MAX_REC_DEFAULT = 2

    // ------------------------------------------------------------ 正在监听的房间（重启后恢复）
    // 前台服务被系统杀掉后 START_STICKY 回来时没有 intent，只能靠这份列表把监听还原。

    /**
     * 保持上次监听状态：重新打开 App 时把上次还在监听的房间自动接着盯上（默认开）。
     * 关掉则每次打开都是「未监听」，需要手动一个个点开始。
     */
    var restoreWatch: Boolean
        get() = sp.getBoolean("restore_watch", true)
        set(v) = sp.edit().putBoolean("restore_watch", v).apply()

    fun watchingRids(): List<String> {
        val raw = sp.getString("watching_rids", "") ?: ""
        return raw.split(',', '\n').map { it.trim() }.filter { it.isNotBlank() }.distinct()
    }

    fun setWatchingRids(rids: Collection<String>) {
        val clean = rids.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(MAX_ROOMS_CAP)
        sp.edit().putString("watching_rids", clean.joinToString(",")).apply()
    }

    fun addWatchingRid(rid: String) {
        if (rid.isBlank()) return
        setWatchingRids(watchingRids() + rid)
    }

    fun removeWatchingRid(rid: String) {
        if (rid.isBlank()) return
        setWatchingRids(watchingRids() - rid)
    }

    /** 开播提醒：主播一开播就发通知（独立于常驻的监听通知） */
    var notifyLive: Boolean
        get() = sp.getBoolean("notify_live", true)
        set(v) = sp.edit().putBoolean("notify_live", v).apply()

    /** 下播提醒：主播下播时发通知 */
    var notifyOffline: Boolean
        get() = sp.getBoolean("notify_offline", true)
        set(v) = sp.edit().putBoolean("notify_offline", v).apply()

    /** 提醒时响铃（关掉则只震动或完全静音） */
    var notifySound: Boolean
        get() = sp.getBoolean("notify_sound", true)
        set(v) = sp.edit().putBoolean("notify_sound", v).apply()

    /** 提醒时震动 */
    var notifyVibrate: Boolean
        get() = sp.getBoolean("notify_vibrate", true)
        set(v) = sp.edit().putBoolean("notify_vibrate", v).apply()

    // ------------------------------------------------------------ 健康检查
    // 对齐 PC 端 record.health.* / refresh.health.* 的默认阈值，只有总开关和「停滞自动重启」
    // 放到设置页，其余阈值按 PC 端默认值固定（自用场景够用，少一个能填错的输入框）

    /** 健康检查总开关：录制启动超时/停滞/反复异常、磁盘不足、监听刷新连续失败 */
    var healthEnabled: Boolean
        get() = sp.getBoolean("health_enabled", true)
        set(v) = sp.edit().putBoolean("health_enabled", v).apply()

    /** 录制停滞时自动重启录制（每场最多 3 次、间隔 5 分钟，与 PC 端 record.health.autoRestart 一致） */
    var healthAutoRestart: Boolean
        get() = sp.getBoolean("health_auto_restart", true)
        set(v) = sp.edit().putBoolean("health_auto_restart", v).apply()

    /** 警告/严重级别的健康告警是否额外发一条通知（提示级只写运行日志） */
    var healthNotify: Boolean
        get() = sp.getBoolean("health_notify", true)
        set(v) = sp.edit().putBoolean("health_notify", v).apply()

    /** 体检粒度（秒） */
    const val HEALTH_TICK_SEC = 15L
    /** 开播 + 录制开关打开，超过这么久还没在录 → 告警 */
    const val HEALTH_STARTUP_TIMEOUT_SEC = 180L
    /** 体积在这个窗口内增长小于 [HEALTH_STALL_MIN_BYTES] 即判定停滞 */
    const val HEALTH_STALL_WINDOW_SEC = 180L
    const val HEALTH_STALL_MIN_BYTES = 65536L
    /** 归档盘剩余低于该值（GB）告警，不足 1GB 升级为严重 */
    const val HEALTH_DISK_FREE_GB = 5L
    /** 统计窗口内录制异常次数达到阈值判定「反复异常」 */
    const val HEALTH_ERROR_LIMIT = 3
    const val HEALTH_ERROR_WINDOW_SEC = 600L
    /** 连续刷新失败达到该次数即告警 */
    const val HEALTH_REFRESH_FAILURE_LIMIT = 3
    /** 超过该时长没有一次刷新成功即告警（且不小于 3 个刷新周期） */
    const val HEALTH_REFRESH_STALL_SEC = 180L
    /** 同一类告警在这个冷却期内只出一次（PC 端 notice.cooldownSec 同口径） */
    const val HEALTH_COOLDOWN_SEC = 600L

    // ------------------------------------------------------------ 房间信息缓存
    // 头像/昵称只是给界面看的，不进归档；但缓存一份，下次开监听/开录制能立刻显示

    fun cachedNick(rid: String): String = sp.getString("nick_$rid", "") ?: ""

    fun cachedTitle(rid: String): String = sp.getString("title_$rid", "") ?: ""

    fun saveRoomInfo(rid: String, nick: String, title: String) {
        sp.edit()
            .putString("nick_$rid", nick)
            .putString("title_$rid", title)
            .apply()
    }

    // ------------------------------------------------------------ 最近监听记录
    // 单房间模型下换台频繁，留一份最近监听过的主播，点一下就能填回去

    /** 一条最近监听记录：房间号 + 主播名（可能还没识别出来）+ 最后监听时间 */
    data class RecentRoom(val rid: String, val nick: String, val at: Long)

    /** 最近监听最多留几条 */
    const val RECENT_MAX = 10

    fun recentRooms(): List<RecentRoom> {
        val raw = sp.getString("recent_rooms", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val rid = o.optString("rid")
                if (rid.isBlank()) null
                else RecentRoom(rid, o.optString("nick"), o.optLong("at"))
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 记一次监听：同一个房间挪到最前并刷新昵称/时间，超过 [RECENT_MAX] 条的丢掉最旧的。
     * [nick] 传空表示暂时不知道主播名，沿用上次记下的名字。
     */
    fun pushRecent(rid: String, nick: String = "") {
        val id = rid.trim()
        if (id.isBlank()) return
        val list = recentRooms().toMutableList()
        val old = list.firstOrNull { it.rid == id }
        list.removeAll { it.rid == id }
        list.add(0, RecentRoom(id, nick.ifBlank { old?.nick.orEmpty() }, System.currentTimeMillis()))
        saveRecent(list.take(RECENT_MAX))
    }

    /** 删掉一条最近监听记录（对话框里每条后面的小叉） */
    fun removeRecent(rid: String) {
        val id = rid.trim()
        if (id.isBlank()) return
        val list = recentRooms()
        if (list.none { it.rid == id }) return
        saveRecent(list.filterNot { it.rid == id })
    }

    private fun saveRecent(list: List<RecentRoom>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(JSONObject().apply {
                put("rid", r.rid)
                put("nick", r.nick)
                put("at", r.at)
            })
        }
        sp.edit().putString("recent_rooms", arr.toString()).apply()
        // 服务里补昵称、界面里换台都会走这里，顺手回写内存态，对话框里的「最近监听」能实时刷新
        AppState.syncRecents()
    }

    /** 清空最近监听记录（对话框里「清空」按钮） */
    fun clearRecent() {
        sp.edit().putString("recent_rooms", "").apply()
        AppState.syncRecents()
    }

    // ------------------------------------------------------------ 使用统计上报
    // 把设备与使用事件回传 PC 端 /client-info（和网页埋点同一个接口、同一套字段）
    // 接口地址不写死：从 GitHub Pages 的 config.json 读 redirectUrl，隧道换域名后自动跟上

    /** 是否允许上报（设置页可关，默认开） */
    var statEnabled: Boolean
        get() = sp.getBoolean("stat_enabled", true)
        set(v) = sp.edit().putBoolean("stat_enabled", v).apply()

    /** 匿名安装 ID：10 位数字，和 PC 端网页埋点的 cid 同形，首次生成后一直复用 */
    var statId: String
        get() = sp.getString("stat_id", "") ?: ""
        set(v) = sp.edit().putString("stat_id", v).apply()

    /** 从 config.json 解析出的接口根地址（形如 https://xxx.cpolar.top，不含 /client-info） */
    var statBase: String
        get() = sp.getString("stat_base", "") ?: ""
        set(v) = sp.edit().putString("stat_base", v).apply()

    /**
     * 手动指定的接口根地址，非空时优先于 config.json。
     * 备用线路全断、或者隧道地址还没同步到 CDN 时，用户自己填一次就能继续收数据。
     */
    var statManual: String
        get() = sp.getString("stat_manual", "") ?: ""
        set(v) = sp.edit().putString("stat_manual", v).apply()

    /** 上次拉通的那个配置源下标，下次优先试它，省得每次先在连不上的源上等满超时 */
    var statSrc: Int
        get() = sp.getInt("stat_src", -1)
        set(v) = sp.edit().putInt("stat_src", v).apply()

    /**
     * 查 IP 归属地要用的 ticket，和网页埋点同源：config.json 里的 `ip.ticket`。
     * 不带 ticket 请求 my.ip.cn 只会得到 "auth error"。
     */
    var statTicket: String
        get() = sp.getString("stat_ticket", "") ?: ""
        set(v) = sp.edit().putString("stat_ticket", v).apply()

    /** 缓存的归属地 JSON（ip/country/province/city/district/isp），10 分钟内复用，和网页一个口径 */
    var statIp: String
        get() = sp.getString("stat_ip", "") ?: ""
        set(v) = sp.edit().putString("stat_ip", v).apply()

    /** 上次查归属地的时间 */
    var statIpAt: Long
        get() = sp.getLong("stat_ip_at", 0L)
        set(v) = sp.edit().putLong("stat_ip_at", v).apply()

    /** 上次拿到接口地址的时间，超过 6 小时重新拉 config.json */
    var statBaseAt: Long
        get() = sp.getLong("stat_base_at", 0L)
        set(v) = sp.edit().putLong("stat_base_at", v).apply()

    /** 最近一次上报结果（如「20:31:02 成功」），设置页直接展示 */
    var statLastResult: String
        get() = sp.getString("stat_last", "") ?: ""
        set(v) = sp.edit().putString("stat_last", v).apply()
}
