package cn.zhangheng.dylive.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import cn.zhangheng.dylive.MainActivity
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Archive
import cn.zhangheng.dylive.core.FlvProbe
import cn.zhangheng.dylive.core.Http
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.core.Quality
import cn.zhangheng.dylive.core.RecQuality
import cn.zhangheng.dylive.core.RoomCache
import cn.zhangheng.dylive.core.StreamSpec
import cn.zhangheng.dylive.core.UsageReporter
import cn.zhangheng.dylive.core.pickFlvBy
import cn.zhangheng.dylive.core.quietly
import cn.zhangheng.dylive.health.HealthLevel
import cn.zhangheng.dylive.health.HealthMonitor
import cn.zhangheng.dylive.record.Sealer
import cn.zhangheng.dylive.record.SegmentWriter
import cn.zhangheng.dylive.record.StopReason
import cn.zhangheng.dylive.resolve.DouyinResolver
import cn.zhangheng.dylive.resolve.ResolveResult
import cn.zhangheng.dylive.resolve.StreamOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 常驻监听 + 录制服务。
 *
 * 前台服务类型用 specialUse：自用侧载不走商店审核，可以避开 dataSync 的
 * "24 小时内累计 6 小时"限制，否则连录两场 4 小时直播就会被系统掐掉。
 */
class MonitorService : Service() {

    companion object {
        private const val CHANNEL_ID = "monitor"

        /**
         * 开播/下播提醒渠道。
         *
         * 原来按「响铃+震动 / 仅震动」建了两条带声音的渠道，实测在小米上不响也不震：
         * ROM 会把渠道的声音/震动按自己的策略吞掉，而且同一条通知 id 反复更新时不再弹横幅。
         * 现在改成：渠道只管「会不会弹横幅」（IMPORTANCE_HIGH），声音和震动由应用自己播放，
         * 每次提醒用一个新 id，尽量保证一定能感知到。
         */
        private const val CH_EVENT_ALERT = "event_alert2"
        private const val CH_EVENT_MUTE = "event_mute"
        /** 之前那版"无声 HIGH 渠道"，不弹横幅，删掉重建 */
        private const val CH_EVENT_ALERT_OLD = "event_alert"
        /** 更早的带声音渠道，同样删掉 */
        private const val CH_EVENT_SOUND_OLD = "event_sound"
        private const val CH_EVENT_VIB_OLD = "event_vib"

        private const val NOTIF_ID = 1001

        /** 提醒通知 id 的起点，运行中按 atomic 递增 */
        private const val EVENT_ID = 1002

        /** 健康告警通知 id 的起点，每条 +1，避免被当成同一条的更新 */
        private const val HEALTH_NOTIFY_BASE = 7300

        private const val ACTION_START = "cn.zhangheng.dylive.action.START"
        private const val ACTION_STOP = "cn.zhangheng.dylive.action.STOP"
        private const val ACTION_START_RECORD = "cn.zhangheng.dylive.action.START_RECORD"
        private const val ACTION_STOP_RECORD = "cn.zhangheng.dylive.action.STOP_RECORD"
        private const val ACTION_REFRESH = "cn.zhangheng.dylive.action.REFRESH"

        /** 设置页「发送测试提醒」：不改变监听状态，只延迟几秒发一条提醒 */
        const val ACTION_TEST_EVENT = "cn.zhangheng.dylive.action.TEST_EVENT"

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

        fun start(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, intent)
        }

        fun stop(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_STOP)
            // 应用在后台时 startService 会被系统挡掉，兜底直接停服务，别让按钮变成"点了没反应"
            val ok = runCatching { ctx.startService(intent) }.isSuccess
            if (!ok) quietly { ctx.stopService(Intent(ctx, MonitorService::class.java)) }
        }

        /** 只开录制（监听没开就一起开），开播即录 */
        fun startRecord(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_START_RECORD)
            ContextCompat.startForegroundService(ctx, intent)
        }

        /** 只停录制，监听继续跑 */
        fun stopRecord(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_STOP_RECORD)
            quietly { ctx.startService(intent) }
        }

        /**
         * 手动刷新一次房间信息（卡片状态胶囊上的刷新按钮，和 PC 端同一个动作）：
         * 把主循环正在进行的那段等待叫停，立刻探测一轮，不用等满刷新间隔。
         */
        fun refresh(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_REFRESH)
            ContextCompat.startForegroundService(ctx, intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var mainJob: Job? = null
    private var tickerJob: Job? = null

    @Volatile
    private var running = false

    /** 用户是否要录制；和 running（监听）分开，停止录制不影响监听 */
    @Volatile
    private var recordWanted = false

    /** 本场被用户手动停过录制：即使开了「开播自动录制」也不再自动开，下播或换台后恢复 */
    @Volatile
    private var autoRecBlocked = false

    /** 同一份意图同步给界面，按钮才能合并成「开始录制 / 停止录制」一个键 */
    private fun setRecordWanted(v: Boolean) {
        recordWanted = v
        AppState.recordWanted.value = v
    }

    /** 正在优雅停止：等主循环收尾、等封片跑完，再真正 stopSelf */
    @Volatile
    private var stopping = false

    /** 上一轮是否在播：用来识别「开播 → 下播」的跳变，避免首轮探测就误报下播 */
    @Volatile
    private var wasLiving = false

    /** 还在跑的封片任务数，停止时等它归零，避免 200MB 的 flv 半途被 cancel 掉 */
    private val pendingSeals = AtomicInteger(0)

    /** 本场已封片分段的累计录制毫秒（分段/重连的空档不计），接在 segStartAt 前面当底数 */
    @Volatile
    private var recAccMs = 0L

    /** 当前这一段开始写流的时刻；和 recAccMs 相加就是本场已录时长 */
    @Volatile
    private var segStartAt = 0L

    /** 分段上限：设置页里可改，每段开始时重新读，改完从下一段生效 */
    private val segBytes: Long get() = Prefs.segMb.toLong() * 1024 * 1024
    private val segMs: Long get() = Prefs.segMin.toLong() * 60_000

    @Volatile
    private var activeCall: Call? = null

    /**
     * 录制中检测到的换档目标：画质检测协程写它、并把当前拉流断掉，
     * 这一段收尾封片后由 recordSession 统一「换新地址重开一段」，与 PC 端
     * 「结束当前录制并重新开始」是同一个动作，只是安卓这边先封片成文件。
     */
    @Volatile
    private var switchTarget: StreamOption? = null

    /** 健康检查要求重开一段（体积停滞自动重启），由体检协程置位、段循环消费 */
    @Volatile
    private var healthRestart = false

    /** 健康告警通知的自增序号 */
    private var healthNotifySeq = 0

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** 网络可用次数：变一次说明网络刚恢复，等待中的轮询/退避立刻重试，不必干等 120s */
    private val netEpoch = AtomicLong(0)

    /** 即时指令（例如刚点了"开始录制"）：让等待中的轮询马上醒来 */
    private val wakeEpoch = AtomicLong(0)

    /**
     * 开播/下播提醒的通知 id：每次递增，保证每条都是"新通知"，系统才会重新响铃弹横幅。
     *
     * 起点按当前时间算，不是固定 EVENT_ID：进程重启后如果又发同一个 id，
     * 系统会当成"同一条通知的更新"，不响铃也不弹横幅（实测复现过）。
     */
    private val eventSeq = AtomicInteger(
        (System.currentTimeMillis() / 1000 % 1_000_000).toInt() + 2_000
    )

    /** 上一条提醒的 id，发新的一条时把它撤掉，通知栏只留最新 */
    private val lastEventId = AtomicInteger(0)
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    /** 当前这场录像的 xxx监听.log，格式与 PC 端一致 */
    @Volatile
    private var logFile: File? = null
    private val logLock = Any()

    /** 头像只在内存里给界面看，按房间号记住上次加载的是谁，避免每轮轮询都重下 */
    @Volatile
    private var avatarKey = ""
    private var avatarJob: Job? = null

    @Volatile
    private var coverKey = ""
    private var coverJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        watchNetwork()
        AppState.fileSink = ::appendLog
        purgeAvatarCache()
    }

    /** 旧版本把头像落到 cache 里过，现在只在内存显示，历史文件顺手清掉 */
    private fun purgeAvatarCache() {
        scope.launch(Dispatchers.IO) {
            quietly {
                cacheDir.listFiles { f -> f.name.startsWith("avatar_") }?.forEach { f ->
                    quietly { f.delete() }
                }
            }
        }
    }

    private fun appendLog(line: String) {
        val f = logFile ?: return
        synchronized(logLock) {
            quietly { f.appendText("${Archive.logTime()} : $line\n") }
        }
    }

    private fun watchNetwork() {
        quietly {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    netEpoch.incrementAndGet()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        }
    }

    private fun unwatchNetwork() {
        quietly {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            netCallback?.let { cm.unregisterNetworkCallback(it) }
        }
        netCallback = null
    }

    /** 等待 ms，期间网络恢复或收到即时指令就提前返回 */
    private suspend fun sleepOrNetwork(ms: Long) {
        val deadline = System.currentTimeMillis() + ms
        val markNet = netEpoch.get()
        val markWake = wakeEpoch.get()
        val markRefresh = AppState.refreshEpoch.get()
        while (running) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return
            delay(minOf(left, 1_000L))
            if (wakeEpoch.get() != markWake) {
                AppState.log("收到即时指令，立即重试")
                return
            }
            if (AppState.refreshEpoch.get() != markRefresh) {
                AppState.log("手动刷新：跳过等待，立即重跑一轮")
                return
            }
            if (netEpoch.get() != markNet) {
                AppState.log("检测到网络恢复，立即重试")
                return
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TEST_EVENT -> {
                // 测试提醒：延迟 5 秒发，用户这时正好退到桌面，才能看到横幅
                scope.launch {
                    delay(5_000)
                    notifyEventPreview()
                    if (!running) stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                setRecordWanted(false)
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_STOP_RECORD -> {
                // 用户主动停的：本场别再自动开录，否则「停止」按钮等于没用
                autoRecBlocked = true
                setRecordWanted(false)
                if (AppState.recording.value) {
                    AppState.status.value = "停止录制中…"
                    AppState.log("停止录制：当前分段封片后继续监听")
                    quietly { activeCall?.cancel() }
                } else {
                    AppState.log("当前没有在录制")
                }
                if (!running) {
                    AppState.recording.value = false
                    stopSelf()
                    return START_NOT_STICKY
                }
                updateNotification()
                return START_STICKY
            }
            ACTION_START_RECORD -> {
                autoRecBlocked = false
                setRecordWanted(true)
            }
            ACTION_REFRESH -> {
                // 卡片上的刷新按钮：叫停主循环的等待，马上重探一轮（服务没在跑就往下走正常启动流程）
                if (running) {
                    AppState.log("手动刷新：${Prefs.webRid}")
                    wakeEpoch.incrementAndGet()
                    updateNotification()
                    return START_STICKY
                }
            }
        }

        startForeground(NOTIF_ID, buildNotification("启动中…"))

        if (!running) {
            stopping = false
            running = true
            acquireLocks()
            AppState.status.value = "启动中"
            sealLeftovers()
            mainJob = scope.launch { monitorLoop() }
            tickerJob = scope.launch {
                while (running) {
                    // 录制中通知要跟着「已录时长/已写大小」走，1 秒一跳；平时 20 秒刷一次就够
                    delay(if (AppState.recording.value) 1_000 else 20_000)
                    updateNotification()
                }
            }
            if (intent?.action == ACTION_START_RECORD) AppState.log("已开启录制：开播即录")
        } else if (intent?.action == ACTION_START_RECORD) {
            AppState.log("已开启录制：开播即录")
            wakeEpoch.incrementAndGet()
            updateNotification()
        } else if (intent?.action == ACTION_START) {
            // 监听中又点了「新增直播监听」：房间号多半变了，立刻唤醒主循环去做切换，
            // 别让用户干等一个 120 秒的轮询间隔
            wakeEpoch.incrementAndGet()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        setRecordWanted(false)
        HealthMonitor.stop()
        AppState.monitoring.value = false
        AppState.recording.value = false
        // 兜底再清一次：服务被系统回收/异常退出时，卡片也不该挂着上一场的开播信息
        AppState.clearLiveInfo()
        AppState.status.value = "空闲"
        quietly { activeCall?.cancel() }
        unwatchNetwork()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 主循环

    /** 待上报「开始监听」的房间号：等首轮接口回来再发，第一次监听新房间也就能带上昵称 */
    @Volatile
    private var statPendingRid: String? = null

    /** 开始等昵称的时刻：接口一直不通也不能让这条事件永远不发 */
    @Volatile
    private var statPendingAt = 0L

    private fun markStatPending(rid: String) {
        statPendingRid = rid
        statPendingAt = System.currentTimeMillis()
    }

    /**
     * 首轮探测回来后补发「开始监听」：昵称优先用接口这一轮给的，其次才是本地缓存。
     * 接口失败（retryable）就再等下一轮；最多等 2 分钟，之后按房间号兜底报一条，免得整条漏记。
     */
    private fun flushStatPending(r: ResolveResult) {
        val rid = statPendingRid ?: return
        val waited = System.currentTimeMillis() - statPendingAt
        if (r.nickName.isBlank() && r.retryable && waited < 120_000) return
        statPendingRid = null
        UsageReporter.monitorStart(rid, r.nickName)
    }

    private suspend fun monitorLoop() {
        var rid = Prefs.webRid
        if (rid.isBlank()) {
            AppState.log("房间号为空，无法监听")
            shutdown()
            return
        }
        AppState.log("开始监听 $rid，探测间隔 ${Prefs.pollSec}s")
        AppState.webRid.value = rid
        AppState.monitoring.value = true
        // 使用统计：先记下要上报的房间，等首轮接口回来再发，这样第一次监听新房间也能带上昵称
        markStatPending(rid)
        // 每次开始监听都重新给「开播自动录制」一次机会
        autoRecBlocked = false
        // 记进「最近监听」，方便下次一键切回来（昵称拿到后还会再刷一次）
        Prefs.pushRecent(rid)
        AppState.log(
            if (Archive.hasAllFiles()) "归档目录：${Archive.root().absolutePath}"
            else "未开启「所有文件访问」，录像先存 ${Archive.root().absolutePath}"
        )
        restoreRoomInfo(rid)
        updateNotification()
        // 健康检查：与监听同生命周期。协程照常起，开关在体检时读 Prefs，
        // 所以在设置里开关它立刻生效，不用重开监听
        HealthMonitor.start(scope, onRestartRecording = ::restartRecordingByHealth, notify = ::notifyHealth)
        if (Prefs.healthEnabled) {
            AppState.log(
                "健康检查已开启：录制启动/停滞/反复异常、磁盘空间、监听刷新，" +
                    "每 ${Prefs.HEALTH_TICK_SEC} 秒体检一次"
            )
        }

        var failCount = 0
        var liveLogged = false

        while (running) {
            // 监听中又新增/换了直播间：立刻切过去，别让面板显示的是老房间
            val want = Prefs.webRid.trim()
            if (want.isNotBlank() && want != rid) {
                AppState.log("切换直播间：$rid → $want")
                if (recordWanted) {
                    // 换台前先把当前这场收尾，免得录到一半把两场混在一个文件里
                    setRecordWanted(false)
                    quietly { activeCall?.cancel() }
                }
                rid = want
                AppState.webRid.value = rid
                AppState.clearLiveInfo()
                restoreRoomInfo(rid)
                Prefs.pushRecent(rid)
                // 换台也算一次「开始监听」，同样等首轮接口回来再报
                markStatPending(rid)
                wasLiving = false
                // 新房间从头算，别把上一个房间手动停录的影响带过来
                autoRecBlocked = false
                liveLogged = false
                failCount = 0
                updateNotification()
            }

            // 兜底页抓到的地址：只有在要录制时才用
            val manual = AppState.takeStreamUrl()
            if (manual != null && recordWanted) {
                AppState.log("使用兜底地址开录")
                AppState.aRouteFailed.value = false
                recordSession(rid, null, manual)
                AppState.living.value = false
                AppState.quality.value = "-"
                AppState.status.value = if (running) "等待开播" else "已停止"
                continue
            }

            val r = DouyinResolver.resolve(rid)
            // 不管开播没开播，这一轮探测回来的时间就是卡片上的「更新于」
            AppState.lastRefreshAt.value = System.currentTimeMillis()
            // 健康检查的「监听刷新」统计：retryable 才算这一轮没刷成
            if (r.retryable) HealthMonitor.noteRefreshFail(r.error ?: "未知原因") else HealthMonitor.noteRefreshOk()
            // 首轮结果到手，补发「开始监听」（带昵称 + 房间号）；之后每轮都是空操作
            flushStatPending(r)
            if (r.living && r.streams.isNotEmpty()) {
                failCount = 0
                AppState.aRouteFailed.value = false
                if (r.avatarUrl.isNotBlank()) loadAvatar(r.avatarUrl, rid)
                if (r.coverUrl.isNotBlank()) loadCoverImage(r.coverUrl, rid)
                // 未录制时也要把主播信息刷上来，界面才和 PC 面板一样有内容
                if (r.nickName.isNotBlank()) AppState.nickName.value = r.nickName
                if (r.title.isNotBlank()) AppState.title.value = r.title
                if (r.nickName.isNotBlank()) {
                    // 昵称/标题拿到就记下来，下次开监听/开录制先显示缓存，不用干等接口
                    Prefs.saveRoomInfo(rid, r.nickName, r.title)
                    // 顺手把「最近监听」里的主播名补上（此前可能只记了房间号）
                    syncRecentNick(rid, r.nickName)
                    updateNotification()
                }
                AppState.online.value = r.userCount.ifBlank { "-" }
                AppState.totalUser.value = r.totalUser
                AppState.likes.value = r.likeCount
                AppState.living.value = true
                // 清晰度按「录制画质」档位显示，跟实际会录的那一路是同一个档（PC 端显示录制清晰度）
                AppState.quality.value = Quality.zh(
                    (r.streams.pickFlvBy(Prefs.recQuality) ?: r.streams.first()).quality
                )
                if (!liveLogged) {
                    // 本场开播时间：只监听不录制时卡片的「开始时间」也不会是空的；开录后会被录制开始时间覆盖
                    AppState.startAt.value = System.currentTimeMillis()
                    // 日志格式沿用 PC 端：在线人数：x，点赞数：y，总观看人数：z（MonitorDataTableGenerate 直接按这个正则吃日志）
                    AppState.log(
                        "开播：${r.nickName.ifBlank { "无昵称" }} ｜ ${r.title.take(30)} ｜ " +
                            "在线人数：${r.userCount}，点赞数：${r.likeCount}，总观看人数：${r.totalUser}"
                    )
                    liveLogged = true
                    // 刚探测到开播：发一次开播提醒（铃声/震动按设置），之后同一场不再重复提醒
                    notifyEvent(true)
                }
                wasLiving = true

                // 开播自动录制：开着这个开关、当前没在录、本场也没被手动停过，就跟着开播自动开录
                if (!recordWanted && Prefs.autoRecord && !autoRecBlocked) {
                    AppState.log("检测到开播，按设置自动开始录制")
                    autoRecBlocked = false
                    setRecordWanted(true)
                }

                if (recordWanted) {
                    recordSession(rid, r, null)
                    AppState.living.value = false
                    AppState.quality.value = "-"
                    AppState.status.value = if (running) "等待开播" else "已停止"
                    AppState.log(if (recordWanted) "本场结束，继续监听" else "录制已停止，继续监听")
                    liveLogged = false
                } else {
                    // 只监听不录制：照样按间隔轮询，等用户点"开始录制"
                    AppState.status.value = "直播中（未录制）"
                    updateNotification()
                    sleepOrNetwork(Prefs.pollDelay())
                }
            } else {
                failCount++
                liveLogged = false
                AppState.living.value = false
                AppState.status.value = "等待开播"
                // 上一轮还在播、这一轮明确未开播 = 主播下播，发一次下播提醒。
                // 网络/风控失败（retryable）不算下播，否则断网一次就误报
                if (wasLiving && !r.retryable) {
                    wasLiving = false
                    // 下播了，这一场结束：之前手动停录的抑制也一起清掉，下次开播照常自动录
                    autoRecBlocked = false
                    // 上一场的在线/点赞/开始时间/流规格/封面都得清掉，否则「等待开播」还挂着这一场的数字
                    AppState.clearSessionInfo()
                    notifyEvent(false)
                    // 没开「循环监听」：这一场播完就收工，不再干等下一场（PC 端 record.isLoop=false 同义）
                    if (!Prefs.loopListen) {
                        AppState.log("本场已结束，「循环监听」关闭，停止监听")
                        shutdown()
                        return
                    }
                }
                // retryable = 网络/风控/在播但没拿到地址，属于 A 路失败，界面才给「兜底取流」
                AppState.aRouteFailed.value = r.retryable
                val why = r.error ?: "未知原因"
                if (r.avatarUrl.isNotBlank()) loadAvatar(r.avatarUrl, rid)
                if (r.coverUrl.isNotBlank()) loadCoverImage(r.coverUrl, rid)
                if (r.nickName.isNotBlank()) {
                    AppState.nickName.value = r.nickName
                    // 未开播也要缓存主播名：接口只在 data.user 里给，拿到了就记下来
                    Prefs.saveRoomInfo(rid, r.nickName, r.title.ifBlank { Prefs.cachedTitle(rid) })
                    // 未开播也得把「最近监听」里的昵称补上，否则刚加进来的记录一直显示「未识别主播」
                    syncRecentNick(rid, r.nickName)
                }
                // 未开播时接口也会带上一场的标题，这里不写进界面：卡片该显示「当前未开播」
                if (failCount == 1 || failCount % 10 == 0) {
                    AppState.log("未开播：$why")
                }
                // 通知内容只跟状态走，不把失败原因塞进去（不然和定时刷新互相打架，看着一直跳）
                updateNotification()
                sleepOrNetwork(Prefs.pollDelay())
            }
        }
        AppState.monitoring.value = false
        AppState.aRouteFailed.value = false
        HealthMonitor.stop()
    }

    // ---------------------------------------------------------------- 录制

    private suspend fun recordSession(webRid: String, first: ResolveResult?, manualUrl: String?) {
        val openedAt = System.currentTimeMillis()
        // 兜底开录时拿不到接口里的主播信息，退回界面已识别的 → 缓存里的，别归档成「未知主播」/无标题
        val nick = first?.nickName.orEmpty().ifBlank { AppState.nickName.value }.ifBlank { Prefs.cachedNick(webRid) }
        val title = first?.title.orEmpty().ifBlank { AppState.title.value }.ifBlank { Prefs.cachedTitle(webRid) }
        val dir = Archive.sessionDir(nick, webRid, openedAt)
        dir.mkdirs()
        val base = Archive.baseName(nick, title, openedAt)
        logFile = Archive.logFile(dir, base)

        AppState.sessionDir.value = dir.absolutePath
        AppState.startAt.value = openedAt
        AppState.bytes.value = 0L
        recAccMs = 0L
        segStartAt = 0L
        AppState.recMs.value = 0L
        AppState.spec.value = StreamSpec()
        AppState.nickName.value = nick
        AppState.title.value = title
        AppState.coverUrl.value = first?.coverUrl.orEmpty()
        AppState.online.value = first?.userCount?.ifBlank { "-" } ?: "-"
        AppState.totalUser.value = first?.totalUser.orEmpty()
        AppState.likes.value = first?.likeCount ?: 0L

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
            AppState.log("接口本轮未给 flv 地址（只有 hls），稍后重试")
            logFile = null
            AppState.sessionDir.value = null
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
         * 候选连续 [QUALITY_CONFIRM] 轮一致才真切，避免抖音实时档位抖动（原画/蓝光来回）把一场切碎；
         * 用户自己改了录制画质档位则立即切，不走复验。每轮顺带把在线/总观看/点赞刷一次，
         * 录制中面板的数字也就跟着走了，不会一直停在开录那一刻。
         */
        suspend fun watchQuality(curQ: String) {
            AppState.log("画质检测已开启：每 ${Prefs.pollSec} 秒校验一次，当前录【${Quality.zh(curQ)}】")
            var miss = 0
            while (running && recordWanted && switchTarget == null) {
                delay(Prefs.pollDelay())
                if (!running || !recordWanted || switchTarget != null) return
                val rr = DouyinResolver.resolve(webRid)
                // 录制期间主循环是不刷新的（都在这条协程里），这一路的探测同样算「监听刷新」，
                // 否则录制一长健康检查会误报「长时间没有刷新成功」
                if (rr.retryable) HealthMonitor.noteRefreshFail(rr.error ?: "未知原因")
                else HealthMonitor.noteRefreshOk()
                // 协程可能已被本段结束时取消：别让老结果去改下一段的状态
                if (!currentCoroutineContext().isActive) return
                if (!rr.living || rr.streams.isEmpty()) {
                    // 录制中这一路接口偶尔会被限流/抖动，不当成下播，也不刷屏，隔几次记一条
                    miss++
                    if (miss == 1 || miss % 10 == 0) {
                        AppState.log("画质检测暂不可用（第 $miss 次）：${rr.error ?: "无流地址"}")
                    }
                    continue
                }
                miss = 0
                if (rr.userCount.isNotBlank()) AppState.online.value = rr.userCount
                if (rr.totalUser.isNotBlank()) AppState.totalUser.value = rr.totalUser
                if (rr.likeCount > 0) AppState.likes.value = rr.likeCount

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
                    AppState.log("录制画质设置改为【${RecQuality.of(want).label}】，立即切换")
                    switchTarget = expected
                    quietly { activeCall?.cancel() }
                    return
                }
                if (pendQ != expected.quality) {
                    pendQ = expected.quality
                    pendCount = 0
                    AppState.log(
                        "录制画质候选变更为【${Quality.zh(expected.quality)}】，" +
                            "每 ${Prefs.pollSec} 秒校验一次，需连续 $QUALITY_CONFIRM 次一致"
                    )
                    continue
                }
                pendCount++
                if (pendCount < QUALITY_CONFIRM) {
                    AppState.log(
                        "录制画质候选【${Quality.zh(expected.quality)}】校验 $pendCount/$QUALITY_CONFIRM 次一致，继续观察"
                    )
                    continue
                }
                AppState.log(
                    "录制画质候选【${Quality.zh(expected.quality)}】连续 $QUALITY_CONFIRM 次校验一致，确认切换"
                )
                switchTarget = expected
                quietly { activeCall?.cancel() }
                return
            }
        }

        while (running && recordWanted) {
            val opt = current ?: break
            seg++
            val file = Archive.segmentFile(dir, base, seg)
            AppState.status.value = "录制中（第 $seg 段）"
            AppState.recording.value = true
            AppState.quality.value = Quality.zh(opt.quality)
            AppState.log("开始第 $seg 段：${Quality.zh(opt.quality)}")

            switchTarget = null
            // 每一段真正开始都通知一次健康检查：体积基线据此重建（换段/换画质/重连都算新的一路）
            HealthMonitor.noteSegmentStart()
            // 兜底地址没有档位可比，跳过画质检测
            val watcher = if (opt.quality == MANUAL_QUALITY) null
            else scope.launch(Dispatchers.IO) { watchQuality(opt.quality) }

            val reason = streamToFile(opt, file)
            watcher?.cancel()
            val sizeMb = file.length() / 1024 / 1024
            val switch = switchTarget
            switchTarget = null
            AppState.log("第 $seg 段结束：${if (switch != null) "画质切换" else reason}，${sizeMb}MB")

            if (file.length() > 200_000) sealAsync(file) else file.delete()

            // 健康检查的「反复异常」统计：只有真正的断流/拉流失败才算，画质切换与分段封片不算
            if (switch == null && reason == StopReason.NETWORK_ERROR) HealthMonitor.noteRecordError()

            // 画质切换：不是断流，不占重连次数、不退避，直接换新地址接着录
            if (switch != null) {
                fails = 0
                pendQ = null
                pendCount = 0
                applied = Prefs.recQuality
                current = switch
                AppState.quality.value = Quality.zh(switch.quality)
                AppState.log(
                    "录制画质已切换【${Quality.zh(opt.quality)} >> ${Quality.zh(switch.quality)}】，结束当前段并重新开始"
                )
                continue
            }

            // 健康检查判定「录制停滞」：主动断开按停滞处理，不占断流重连次数，重取地址后接着录
            if (healthRestart) {
                healthRestart = false
                fails = 0
                if (!running || !recordWanted) break
                AppState.log("健康检查：录制停滞，已断开当前段并重新取地址")
                sleepOrNetwork(2_000L)
                if (!running || !recordWanted) break
                val rh = DouyinResolver.resolve(webRid)
                if (rh.living && rh.streams.isNotEmpty()) {
                    current = rh.streams.pickFlvBy(Prefs.recQuality) ?: current
                    AppState.quality.value = Quality.zh(current.quality)
                    AppState.aRouteFailed.value = false
                } else if (rh.retryable) {
                    AppState.aRouteFailed.value = true
                    AppState.log("健康检查重取地址失败：${rh.error}")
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
            fails++
            if (fails > MAX_RETRY) {
                AppState.log("连续重连 $MAX_RETRY 次失败，结束本场")
                break
            }
            val waitMs = minOf(30_000L, 3_000L * fails)
            AppState.log("${waitMs / 1000}s 后重新取地址重连")

            val retryManual = AppState.takeStreamUrl()
            if (retryManual != null) {
                current = StreamOption(MANUAL_QUALITY, retryManual, false)
                AppState.aRouteFailed.value = false
                delay(waitMs)
                continue
            }

            sleepOrNetwork(waitMs)
            if (!running || !recordWanted) break
            val r = DouyinResolver.resolve(webRid)
            if (r.living && r.streams.isNotEmpty()) {
                current = r.streams.pickFlvBy(Prefs.recQuality) ?: r.streams.first()
                AppState.quality.value = Quality.zh(current.quality)
                AppState.aRouteFailed.value = false
            } else if (r.retryable) {
                // 网络/接口抖动不等于下播，保留旧地址继续按退避重连
                AppState.aRouteFailed.value = true
                AppState.log("取地址失败（$fails/$MAX_RETRY）：${r.error}")
            } else {
                AppState.aRouteFailed.value = false
                AppState.log("已下播，结束本场（${r.error ?: "未开播"}）")
                // 本场到此为止：实时数据先清掉，别让「等待开播」还挂着这一场的在线/点赞/规格
                AppState.clearSessionInfo()
                break
            }
        }

        AppState.sessionDir.value = null
        AppState.bytes.value = 0L
        AppState.recording.value = false
        logFile = null
    }

    /** 主播头像只放内存给界面用，不写归档；但缓存一份，下次开始监听/录制立刻有图 */
    private fun loadAvatar(url: String, key: String) {
        if (avatarKey == key && AppState.avatar.value != null) return
        avatarKey = key
        avatarJob?.cancel()
        avatarJob = scope.launch(Dispatchers.IO) {
            quietly {
                val bytes = fetchBytes(url) ?: return@quietly
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@quietly
                AppState.avatar.value = bmp
                RoomCache.saveAvatar(key, bytes)
            }
        }
    }

    /** 开监听/开录制时先把上次缓存的主播名、标题、头像铺上，接口回来再刷新 */
    private fun restoreRoomInfo(rid: String) = RoomCache.restoreIntoState(rid)

    /**
     * 把「最近监听」里这条记录的昵称补成真名。
     * 开播/未开播两条分支都要调：刚加进来的记录最初只有房间号，接口一给出昵称就得刷掉「未识别主播」。
     */
    private fun syncRecentNick(rid: String, nick: String) {
        if (nick.isBlank()) return
        if (Prefs.recentRooms().firstOrNull { it.rid == rid }?.nick != nick) {
            Prefs.pushRecent(rid, nick)
        }
    }

    /** 直播间封面也放内存，未开录时界面照样有图，和 PC 面板一致 */
    private fun loadCoverImage(url: String, key: String) {
        if (url.isBlank()) return
        if (coverKey == key && AppState.cover.value != null) return
        coverKey = key
        coverJob?.cancel()
        coverJob = scope.launch(Dispatchers.IO) {
            quietly {
                val bytes = fetchBytes(url) ?: return@quietly
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@quietly
                AppState.cover.value = bmp
            }
        }
    }

    private fun fetchBytes(url: String): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DouyinResolver.UA)
            .header("Referer", DouyinResolver.REFERER)
            .get()
            .build()
        return Http.client.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.bytes() else null
        }
    }
    /** 封面图落到 <场次目录>/xxx封面.jpg，失败无所谓 */
    private fun downloadCover(url: String, dst: File, nick: String) {
        if (url.isBlank()) return
        scope.launch(Dispatchers.IO) {
            quietly {
                if (dst.exists()) return@quietly
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", DouyinResolver.UA)
                    .header("Referer", DouyinResolver.REFERER)
                    .get()
                    .build()
                Http.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body ?: return@use
                    dst.outputStream().use { out -> body.byteStream().copyTo(out) }
                    AppState.coverPath.value = dst.absolutePath
                    AppState.log("封面已保存：${dst.name}")
                }
                if (!dst.exists()) AppState.log("封面下载失败（忽略）：$nick")
            }
        }
    }

    private suspend fun streamToFile(opt: StreamOption, file: File): StopReason =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(opt.url)
                .header("User-Agent", DouyinResolver.UA)
                .header("Referer", DouyinResolver.REFERER)
                .header("Accept", "*/*")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .get()
                .build()

            val call = Http.mediaClient.newCall(req)
            activeCall = call
            Log.i("DyLive", "拉流 ${opt.quality} hls=${opt.isHls} ${opt.url.substringAfter("//").take(70)}")
            var reason = StopReason.NETWORK_ERROR
            // 本段起算点：本场已录时长 = 之前各段的 recAccMs + 这一段写了多久
            val recBase = recAccMs
            val segStart = System.currentTimeMillis()
            segStartAt = segStart

            try {
                call.execute().use { resp ->
                    Log.i("DyLive", "拉流响应 HTTP ${resp.code} ct=${resp.header("Content-Type")}")
                    if (!resp.isSuccessful) {
                        AppState.log("拉流失败：HTTP ${resp.code}")
                        return@use
                    }
                    val input = resp.body?.byteStream() ?: return@use

                    SegmentWriter(file).use { writer ->
                        val probe = FlvProbe()
                        val buf = ByteArray(BUF_SIZE)
                        var lastSpecAt = System.currentTimeMillis()
                        while (running && recordWanted) {
                            val n = try {
                                input.read(buf)
                            } catch (e: Exception) {
                                // 画质切换是自己 cancel 掉的，别当成断流报错
                                if (switchTarget == null) AppState.log("读流中断：${e.javaClass.simpleName}")
                                -1
                            }
                            if (n <= 0) break
                            writer.write(buf, n)
                            probe.feed(buf, n)
                            AppState.bytes.value += n.toLong()
                            // 每秒把「已录时长/分辨率/帧率/编码/码率」刷到界面；
                            // 码率口径与 PC 端 FlvStreamRecorder.getBitrate 完全一致：bytes*8/(秒*1024)，单位 kbps
                            val now = System.currentTimeMillis()
                            if (now - lastSpecAt >= 1000) {
                                val elapsed = maxOf(1L, writer.elapsedMs)
                                val kbps = (writer.bytes * 8 / (elapsed / 1000.0 * 1024)).toInt()
                                lastSpecAt = now
                                AppState.spec.value = probe.snapshot(kbps)
                                AppState.recMs.value = recBase + (now - segStart).coerceAtLeast(0)
                            }
                            if (writer.bytes >= segBytes || writer.elapsedMs >= segMs) {
                                reason = StopReason.SEGMENT_FULL
                                break
                            }
                        }
                        if (!running || !recordWanted) reason = StopReason.STOPPED
                        Log.i("DyLive", "读流结束：已写 ${writer.bytes}B，reason=$reason")
                    }
                }
            } catch (e: Exception) {
                Log.i("DyLive", "拉流异常：${e.javaClass.name}: ${e.message}")
                if (switchTarget != null) {
                    // 画质切换主动断流：既不算断流失败，也不写停止
                } else if (running) {
                    AppState.log("拉流异常：${e.message}")
                } else {
                    reason = StopReason.STOPPED
                }
            } finally {
                activeCall = null
                // 本段收尾：把这段真正写流的时间并进本场，断流重连的空档不计
                recAccMs = recBase + (System.currentTimeMillis() - segStart).coerceAtLeast(0)
                AppState.recMs.value = recAccMs
            }
            if (switchTarget != null) reason = StopReason.QUALITY_SWITCH
            reason
        }

    /** 上次被系统杀掉/装包打断时，分段只剩 .flv 没封片，这里开机补一次 */
    private fun sealLeftovers() {
        scope.launch(Dispatchers.IO) {
            val root = Archive.root()
            if (!root.exists()) return@launch
            val olds = root.walkTopDown()
                .filter { it.isFile && it.extension == "flv" }
                .toList()
            var sealed = 0
            for (f in olds) {
                if (f.length() < 200_000) {
                    quietly { f.delete() }
                    continue
                }
                val mp4 = File(f.parentFile, f.nameWithoutExtension + ".mp4")
                if (mp4.exists()) continue
                if (Sealer.seal(f, mp4)) {
                    sealed++
                    quietly { f.delete() }
                }
            }
            if (sealed > 0) AppState.log("补封上次残留片段 $sealed 个")
        }
    }

    private fun sealAsync(flv: File) {
        pendingSeals.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            try {
                val mp4 = File(flv.parentFile, flv.nameWithoutExtension + ".mp4")
                val ok = Sealer.seal(flv, mp4)
                if (ok) {
                    AppState.log("已封片 ${mp4.name}（${mp4.length() / 1024 / 1024}MB）")
                    quietly { flv.delete() }
                } else {
                    AppState.log("封片失败，保留 ${flv.name}")
                }
            } finally {
                pendingSeals.decrementAndGet()
            }
        }
    }

    // ---------------------------------------------------------------- 锁

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF 在新系统等价于 FULL，但旧机仍需它
    private fun acquireLocks() {
        quietly {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dylive:record").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L)
            }
        }
        quietly {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dylive:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        quietly { wakeLock?.takeIf { it.isHeld }?.release() }
        quietly { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
    }

    // ---------------------------------------------------------------- 通知

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "星曦向荣直播监听", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "监听与录制状态"
                    setShowBadge(false)
                }
            )
        }

        // 开播/下播提醒。
        //
        // 实测：渠道 importance=HIGH 但 sound=null 且不开震动时，系统把它当"静默通知"，
        // 只默默进通知栏，连横幅都不给（小米 API 37 上复现）。
        // 所以这里必须让渠道本身带声音+震动模式，才有弹横幅的资格；
        // 声音和震动另外再由应用按设置自己播一次，避免 MIUI 把渠道声音吞掉时完全没感知。
        quietly {
            if (nm.getNotificationChannel(CH_EVENT_ALERT) == null) {
                val alertUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                nm.createNotificationChannel(
                    NotificationChannel(
                        CH_EVENT_ALERT, "开播下播提醒（弹窗 · 响铃 · 震动）", NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "主播开播/下播时弹出横幅，并响铃震动"
                        setSound(
                            alertUri,
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        enableVibration(true)
                        vibrationPattern = longArrayOf(0, 400, 200, 400)
                        setShowBadge(true)
                    }
                )
            }
            if (nm.getNotificationChannel(CH_EVENT_MUTE) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CH_EVENT_MUTE, "开播下播提醒（静音）", NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "只在通知栏留一条，不响也不震"
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                    }
                )
            }
            // 清掉早期建过的渠道，系统通知设置里别留没用的条目
            nm.deleteNotificationChannel(CH_EVENT_SOUND_OLD)
            nm.deleteNotificationChannel(CH_EVENT_VIB_OLD)
            nm.deleteNotificationChannel(CH_EVENT_ALERT_OLD)
            nm.cancel(EVENT_ID)
        }
    }

    /**
     * 提醒铃声：用系统默认通知音，音频用途标成通知，不抢媒体焦点。
     *
     * 为什么不靠渠道自己响：渠道虽然配了 sound，实测在小米上并不播（audio 里查不到任何播放记录），
     * 所以铃声一律由应用自己播，这句才是真正"能听见"的那一步。
     */
    private fun playAlertSound() {
        quietly {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: return@quietly
            val ringtone = RingtoneManager.getRingtone(this, uri) ?: return@quietly
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
        }
    }

    /**
     * 提醒震动：0-400-200-400 的短振两下，和渠道里配的节奏一致。
     *
     * 渠道本身也开了震动，但那套要过 ROM 的策略；这里用应用自己再震一次做兜底。
     * 必须带 usage = NOTIFICATION：不带用途时系统记成 UNKNOWN，MIUI 会按"未知用途"丢掉。
     */
    private fun vibrateAlert() {
        quietly {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return@quietly
            val wave = VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400), -1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                vibrator.vibrate(wave, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
            } else {
                vibrator.vibrate(wave)
            }
        }
    }

    /**
     * 发一条开播 / 下播提醒。用户主动停止监听不算下播（那条路径不会走到这里）。
     *
     * 两个实测踩过的坑：
     * 1. 声音和震动不能只靠通知渠道——小米上渠道配了铃声/震动照样不响，所以这里自己播；
     * 2. 同一条通知 id 反复更新，ROM 不会再弹横幅，所以每次提醒都换一个新 id。
     */
    /** 健康检查判定「录制停滞」时调用：置位 + 断掉当前拉流，段循环会按停滞重启收尾 */
    private fun restartRecordingByHealth() {
        if (!running || !recordWanted) return
        healthRestart = true
        quietly { activeCall?.cancel() }
    }

    /**
     * 健康告警通知：走「无声」渠道，只提醒不响铃不震动——健康告警不是直播事件，
     * 不该和开播提醒抢注意力；每条用新 id，免得被系统当成上一条的更新。
     */
    private fun notifyHealth(level: HealthLevel, title: String, detail: String) {
        if (!Prefs.healthNotify) return
        quietly {
            val open = PendingIntent.getActivity(
                this, 5, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            healthNotifySeq = (healthNotifySeq + 1) % 1000
            val n = NotificationCompat.Builder(this, CH_EVENT_MUTE)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title)
                .setContentText(detail)
                .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                .setAutoCancel(true)
                .setContentIntent(open)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setWhen(System.currentTimeMillis())
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(HEALTH_NOTIFY_BASE + healthNotifySeq, n)
        }
    }

    private fun notifyEvent(live: Boolean) {
        if (!running || stopping) return
        if (live && !Prefs.notifyLive) return
        if (!live && !Prefs.notifyOffline) return

        val rid = AppState.webRid.value.ifBlank { Prefs.webRid }
        val nick = AppState.nickName.value.trim()
            .ifBlank { Prefs.cachedNick(rid) }
            .ifBlank { "主播" }
        val text = if (live) {
            "$nick 正在直播 ｜ ${AppState.title.value.ifBlank { "点击进入面板" }} ｜ 房间 $rid"
        } else {
            "$nick 已下播 ｜ 房间 $rid"
        }
        postEvent(
            title = if (live) "开播提醒 · $nick" else "下播提醒 · $nick",
            text = text,
            logLabel = if (live) "已发送开播提醒" else "已发送下播提醒"
        )
    }

    /**
     * 设置页的「发送测试提醒」。
     *
     * 为什么要有这个：提醒是不是真能响/震/弹横幅，只有亲手试一次最清楚；
     * 而且系统在应用处于前台时会压掉自家通知的横幅，所以在 App 里等是等不到的。
     */
    private fun notifyEventPreview() {
        postEvent(
            title = "测试提醒 · 星曦向荣直播监听",
            text = "看到这条横幅 + 听到提示音 + 手机震动，说明开播提醒通着。房间 ${Prefs.webRid}",
            logLabel = "已发送测试提醒"
        )
    }

    /** 发提醒通知 + 响铃 + 震动，开播/下播/测试三条路径共用 */
    private fun postEvent(title: String, text: String, logLabel: String) {
        val wantSound = Prefs.notifySound
        val wantVibrate = Prefs.notifyVibrate
        val channel = if (wantSound || wantVibrate) CH_EVENT_ALERT else CH_EVENT_MUTE
        quietly {
            val open = PendingIntent.getActivity(
                this, 4, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(open)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // 不指定 category：MIUI 会把 category=event 的通知归到自己那套"活动提醒"里，
                // 反而更不容易弹横幅，这里交给系统按普通高优先级通知处理。
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                // 不要 setDefaults(DEFAULT_ALL)：铃声由渠道按系统策略播，
                // 再叠一层默认值会和渠道重复，也会触发 NotificationVibratorHelper 异常。
                .setWhen(System.currentTimeMillis())
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 每次一个新 id：同 id 更新时系统不再弹横幅，等于提醒被吃掉。
            // 新通知发出去以后再把上一条提醒撤掉，通知栏里始终只留最新一条。
            val newId = eventSeq.incrementAndGet()
            val oldId = lastEventId.getAndSet(newId)
            nm.notify(newId, n)
            if (oldId > 0) nm.cancel(oldId)
        }
        // 铃声与震动都由应用自己播：渠道那套在小米上不落地（实测无播放记录）
        if (wantSound) playAlertSound()
        if (wantVibrate) vibrateAlert()
        val tag = when {
            wantSound && wantVibrate -> "响铃+震动"
            wantSound -> "响铃"
            wantVibrate -> "仅震动"
            else -> "静音"
        }
        AppState.log("$logLabel（$tag）")
    }

    /**
     * 通知副标题：只按"当前状态"输出一句固定文案。
     *
     * 不能把探测失败原因（"未开播（status=4）"这种）塞进来：
     * 主循环每轮带原因刷一次、定时器每 20 秒又刷回"等待开播"，
     * 下拉通知栏就看到两句话来回跳。失败原因只写进运行日志。
     */
    private fun contentText(): String {
        val rid = Prefs.webRid
        return when {
            // 录制中：已录时长 + 已写大小，口径和 PC 面板「已录制 00:12 ｜ 12.3 MB」一致
            AppState.recording.value ->
                "录制中 · ${durText(AppState.recMs.value)} · 已写 ${sizeText(AppState.bytes.value)} · ${AppState.quality.value}"
            AppState.living.value -> "直播中（未录制） · ${AppState.quality.value} · $rid"
            AppState.monitoring.value -> "等待开播 · $rid"
            else -> "已停止"
        }
    }

    /** 00:00 / 1:02:03 —— 和 PC 面板的录制时长格式一致 */
    private fun durText(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = total % 3600 / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /** 不足 1GB 用 MB（保留一位小数），超过就切 GB，避免通知栏出现「10240MB」 */
    private fun sizeText(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024) "%.2f GB".format(mb / 1024.0) else "%.1f MB".format(mb)
    }

    /** 通知标题带上主播昵称，锁屏/下拉一眼知道在录谁 */
    private fun notificationTitle(): String {
        val nick = AppState.nickName.value.trim()
        if (nick.isBlank()) return "星曦向荣直播监听"
        val short = if (nick.length > 12) nick.take(12) + "…" else nick
        return "星曦向荣直播监听 · $short"
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 2, Intent(this, MonitorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopRec = PendingIntent.getService(
            this, 3, Intent(this, MonitorService::class.java).setAction(ACTION_STOP_RECORD),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(notificationTitle())
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (AppState.recording.value) builder.addAction(0, "停止录制", stopRec)
        builder.addAction(0, "停止监听", stop)
        return builder.build()
    }

    private fun updateNotification() {
        quietly {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(contentText()))
        }
    }

    // ---------------------------------------------------------------- 收尾

    private fun shutdown() {
        if (stopping) return
        stopping = true
        running = false
        setRecordWanted(false)
        releaseLocks()
        AppState.living.value = false
        AppState.status.value = "停止中…"
        AppState.log("正在停止：等待当前分段封片")
        // 点了停止就把上一场的开播信息清掉（开始时间/在线/清晰度/封面），别让卡片看着像还在播
        AppState.clearLiveInfo()
        wasLiving = false
        quietly { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(EVENT_ID) }
        // 只打断读流，让录制协程自己把这一段 close 掉并交给封片，不要 cancel 它
        quietly { activeCall?.cancel() }
        tickerJob?.cancel()

        scope.launch {
            // 1) 等主循环退出（它会写好"第 N 段结束"并把 flv 交给封片）
            withTimeoutOrNull(30_000) { mainJob?.join() }
            // 2) 等封片跑完：200MB 转封装大约几十秒，给足 3 分钟
            var waited = 0L
            while (pendingSeals.get() > 0 && waited < 180_000) {
                delay(500)
                waited += 500
            }
            AppState.status.value = "已停止"
            AppState.monitoring.value = false
            AppState.recording.value = false
            AppState.log("已停止监听")
            quietly { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }
}
