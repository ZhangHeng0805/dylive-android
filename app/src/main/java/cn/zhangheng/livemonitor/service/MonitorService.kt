package cn.zhangheng.livemonitor.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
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
import cn.zhangheng.livemonitor.MainActivity
import cn.zhangheng.livemonitor.core.AppState
import cn.zhangheng.livemonitor.core.Archive
import cn.zhangheng.livemonitor.core.Prefs
import cn.zhangheng.livemonitor.core.RoomCache
import cn.zhangheng.livemonitor.core.RoomId
import cn.zhangheng.livemonitor.core.RoomState
import cn.zhangheng.livemonitor.core.RiskControl
import cn.zhangheng.livemonitor.core.SessionHub
import cn.zhangheng.livemonitor.core.quietly
import cn.zhangheng.livemonitor.health.HealthLevel
import cn.zhangheng.livemonitor.record.Sealer
import cn.zhangheng.livemonitor.session.RoomSession
import cn.zhangheng.livemonitor.session.SessionHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 常驻监听 + 录制服务，同时托管多个直播间的会话。
 *
 * 每个房间是一份 [RoomSession]（自己的轮询、录制、健康检查、日志文件），
 * 服务本身只负责跨房间的事：前台通知、锁、网络回调、封片队列、开播提醒、健康告警。
 *
 * 前台服务类型用 specialUse：自用侧载不走商店审核，可以避开 dataSync 的
 * "24 小时内累计 6 小时"限制，否则连录两场 4 小时直播就会被系统掐掉。
 */
class MonitorService : Service(), SessionHost {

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

        /** 单个封片任务的超时上限：正常 59MB 段实测 2.7 秒，90 秒还不完就是卡死了 */
        private const val SEAL_TIMEOUT_MS = 90_000L

        /** 启动时补封只看最近一天内的残片 */
        private const val LEFTOVER_MAX_AGE_MS = 24 * 60 * 60 * 1000L

        /**
         * 同时监听的房间上限。
         *
         * 不再是编译期常量：设置页隐藏区里可以调（1–5，默认 3），多房间是这一版的主要能力。
         */
        private val maxRooms: Int get() = Prefs.maxRooms

        private const val ACTION_START = "cn.zhangheng.livemonitor.action.START"
        private const val ACTION_STOP = "cn.zhangheng.livemonitor.action.STOP"
        private const val ACTION_START_RECORD = "cn.zhangheng.livemonitor.action.START_RECORD"
        private const val ACTION_STOP_RECORD = "cn.zhangheng.livemonitor.action.STOP_RECORD"
        private const val ACTION_REFRESH = "cn.zhangheng.livemonitor.action.REFRESH"
        private const val ACTION_RESTORE = "cn.zhangheng.livemonitor.action.RESTORE"
        private const val EXTRA_RID = "cn.zhangheng.livemonitor.extra.RID"

        /** 通知栏动作里表示「所有房间」：多房间时按钮写「全部停止监听 / 停止全部录制」 */
        private const val ALL_ROOMS = "*"

        /** 设置页「发送测试提醒」：不改变监听状态，只延迟几秒发一条提醒 */
        const val ACTION_TEST_EVENT = "cn.zhangheng.livemonitor.action.TEST_EVENT"

        fun start(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, intent)
        }

        /**
         * 接着上次的监听列表跑（设置里「保持上次监听状态」打开时，打开 App 就走这里）。
         * 只恢复监听，不恢复「是否在录制」——录制要不要开还得看房间自己的「开播自动录制」。
         */
        fun restoreAll(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_RESTORE)
            ContextCompat.startForegroundService(ctx, intent)
        }

        fun start(ctx: Context, rid: String) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RID, rid)
            ContextCompat.startForegroundService(ctx, intent)
        }

        fun stop(ctx: Context) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_STOP)
            // 应用在后台时 startService 会被系统挡掉，兜底直接停服务，别让按钮变成"点了没反应"
            val ok = runCatching { ctx.startService(intent) }.isSuccess
            if (!ok) quietly { ctx.stopService(Intent(ctx, MonitorService::class.java)) }
        }

        fun stop(ctx: Context, rid: String) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_STOP)
                .putExtra(EXTRA_RID, rid)
            val ok = runCatching { ctx.startService(intent) }.isSuccess
            if (!ok) quietly { ctx.stopService(Intent(ctx, MonitorService::class.java)) }
        }

        /** 只开录制（监听没开就一起开），开播即录 */
        fun startRecord(ctx: Context, rid: String) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_START_RECORD)
                .putExtra(EXTRA_RID, rid)
            ContextCompat.startForegroundService(ctx, intent)
        }

        fun startRecord(ctx: Context) = startRecord(ctx, Prefs.webRid)

        /** 只停录制，监听继续跑 */
        fun stopRecord(ctx: Context, rid: String) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_STOP_RECORD)
                .putExtra(EXTRA_RID, rid)
            quietly { ctx.startService(intent) }
        }

        fun stopRecord(ctx: Context) = stopRecord(ctx, Prefs.webRid)

        /**
         * 手动刷新一次房间信息（卡片状态胶囊上的刷新按钮，和 PC 端同一个动作）：
         * 把该房间主循环正在进行的那段等待叫停，立刻探测一轮，不用等满刷新间隔。
         */
        fun refresh(ctx: Context, rid: String) {
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_REFRESH)
                .putExtra(EXTRA_RID, rid)
            ContextCompat.startForegroundService(ctx, intent)
        }

        fun refresh(ctx: Context) = refresh(ctx, Prefs.webRid)

        private const val ACTION_ROOM_SETTINGS = "cn.zhangheng.livemonitor.action.ROOM_SETTINGS"
        private const val ACTION_DROP_ROOM = "cn.zhangheng.livemonitor.action.DROP_ROOM"
        private const val EXTRA_POLL = "cn.zhangheng.livemonitor.extra.POLL"
        private const val EXTRA_LOOP = "cn.zhangheng.livemonitor.extra.LOOP"
        private const val EXTRA_AUTO = "cn.zhangheng.livemonitor.extra.AUTO"

        /**
         * 改某个房间自己的监听频率 / 循环监听 / 开播自动录制。
         *
         * 先把设置落到磁盘和内存里（服务没在跑时也要立刻生效），再叫服务把活着的会话按新设置跑。
         */
        fun setRoomSettings(ctx: Context, rid: String, pollSec: Int, loop: Boolean, autoRec: Boolean) {
            if (rid.isBlank()) return
            Prefs.setPollSecOf(rid, pollSec)
            Prefs.setLoopOf(rid, loop)
            Prefs.setAutoRecordOf(rid, autoRec)
            SessionHub.patch(rid) { it.copy(pollSec = pollSec, loop = loop, autoRec = autoRec) }
            AppState.logRoom(rid, msg = "房间设置：频率 ${pollSec}s / 循环监听 ${if (loop) "开" else "关"} / 开播自动录制 ${if (autoRec) "开" else "关"}")
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_ROOM_SETTINGS)
                .putExtra(EXTRA_RID, rid)
                .putExtra(EXTRA_POLL, pollSec)
                .putExtra(EXTRA_LOOP, loop)
                .putExtra(EXTRA_AUTO, autoRec)
            quietly { ctx.startService(intent) }
        }

        /** 从列表里彻底移除一个房间（只会对没在监听的房间调用；在监听的要先停） */
        fun removeRoom(ctx: Context, rid: String) {
            if (rid.isBlank()) return
            Prefs.removeWatchingRid(rid)
            SessionHub.remove(rid)
            if (Prefs.webRid == rid) Prefs.webRid = ""
            AppState.logRoom(rid, msg = "移除房间（停止监听并清掉房间设置）")
            val intent = Intent(ctx, MonitorService::class.java).setAction(ACTION_DROP_ROOM)
                .putExtra(EXTRA_RID, rid)
            quietly { ctx.startService(intent) }
        }
    }

    override val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 房间号 → 会话。P1 上限 1 个，结构上已经是多房间 */
    private val sessions = ConcurrentHashMap<String, RoomSession>()

    private var tickerJob: Job? = null

    /** 正在优雅停止：等主循环收尾、等封片跑完，再真正 stopSelf */
    @Volatile
    private var stopping = false

    /** 还在跑的封片任务数，停止时等它归零，避免 200MB 的 flv 半途被取消 */
    private val pendingSeals = AtomicInteger(0)

    /**
     * 封片线程池。
     *
     * 原来是单线程队列，实测被一个 669KB 的旧残片堵死：那段 flv 结构坏了，
     * MediaMuxer 在写样本时永久阻塞，结果后面所有房间、所有正常段的封片全排在它后面不动，
     * 「停止监听」也一直等不到封片结束。现在改成两条线程 + 超时看门狗：
     * 一个坏文件最多占掉一条线程，看门狗到点放弃该任务并把池换新，正常段不会被牵连。
     */
    private var sealExec: ExecutorService = newSealPool()

    private fun newSealPool(): ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "livemonitor-seal").apply { isDaemon = true }
    }

    /** 网络可用次数：变一次说明网络刚恢复，所有会话的等待立刻重试 */
    private val netEpochNum = AtomicLong(0)

    /** 即时指令（例如刚点了"开始录制"）：让所有会话的等待马上醒来 */
    private val wakeEpochNum = AtomicLong(0)

    /**
     * 开播/下播提醒的通知 id：每次递增，保证每条都是"新通知"，系统才会重新响铃弹横幅。
     *
     * 起点按当前时间算，不是固定 EVENT_ID：进程重启后如果又发同一个 id，
     * 系统会当成"同一条通知的更新"，不响铃也不弹横幅（实测复现过）。
     */
    private val eventSeq = AtomicInteger(
        (System.currentTimeMillis() / 1000 % 1_000_000).toInt() + 2_000
    )

    /** 每个房间上一条提醒的 id：发新的一条时把它撤掉，通知栏里同一房间只留最新 */
    private val lastEventIds = ConcurrentHashMap<String, Int>()

    /** 健康告警通知的自增序号 */
    private var healthNotifySeq = 0

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    // ---------------------------------------------------------------- SessionHost

    override fun netEpoch(): Long = netEpochNum.get()

    override fun wakeEpoch(): Long = wakeEpochNum.get()

    override fun wakeAll() {
        wakeEpochNum.incrementAndGet()
    }

    override fun onStateChanged() {
        updateNotification()
    }

    override fun onEvent(live: Boolean, rid: String) {
        val st = SessionHub.byRid(rid) ?: return
        if (stopping) return
        notifyEvent(live, st)
    }

    override fun onSessionFinished(rid: String) {
        // 会话自己收工（循环监听关着，本场播完）：等它这一段封完片再收
        Prefs.removeWatchingRid(rid)
        scope.launch {
            waitSeals()
            sessions.remove(rid)?.dispose()
            if (sessions.isEmpty()) finishService() else updateNotification()
        }
    }

    /** 同时录制路数还有没有名额：已经在录的房间再点一次不算新增 */
    override fun canStartRecord(rid: String): Boolean {
        val rec = SessionHub.rooms.value.count { it.recording && it.rid != rid }
        val wanted = SessionHub.rooms.value.count { it.recordWanted && !it.recording && it.rid != rid }
        return rec + wanted < Prefs.maxRec
    }

    /** 一路录制结束：排队等名额的房间立刻重跑一轮，不用等到下一个 60 秒 */
    override fun onRecordSlotFree() {
        val waiting = SessionHub.rooms.value.filter { it.recWait }.map { it.rid }
        if (waiting.isEmpty()) return
        AppState.log("录制名额空出，唤醒排队房间 ${waiting.size} 个")
        waiting.forEach { sessions[it]?.requestRefresh() }
    }

    override fun seal(flv: File) {
        pendingSeals.incrementAndGet()
        AppState.log("提交封片 ${flv.name}（${flv.length() / 1024 / 1024}MB）")
        // 只扣一次计数：正常结束走 finally，看门狗放弃时也扣，用标记避免扣两次
        val counted = AtomicInteger(1)
        val release = {
            if (counted.getAndSet(0) == 1) pendingSeals.decrementAndGet()
        }
        val future = try {
            sealExec.submit {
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
                    release()
                }
            }
        } catch (t: Throwable) {
            release()
            AppState.log("封片任务提交失败 ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        // 看门狗：正常一段 59MB 实测 2.7 秒，90 秒还没完就是卡死
        scope.launch {
            delay(SEAL_TIMEOUT_MS)
            if (!future.isDone) {
                AppState.log(
                    "封片超时 ${SEAL_TIMEOUT_MS / 1000}s，放弃 ${flv.name}（保留 flv 原件，封片线程换新）"
                )
                future.cancel(true)
                release()
                recycleSealPool()
            }
        }
    }

    /** 卡死的封片线程 interrupt 不掉（卡在 native muxer），只能把池整体换掉，让后续任务不受影响 */
    @Synchronized
    private fun recycleSealPool() {
        val old = sealExec
        sealExec = newSealPool()
        quietly { old.shutdownNow() }
    }

    override fun notifyHealth(level: HealthLevel, title: String, detail: String) {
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

    // ---------------------------------------------------------------- 生命周期

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        watchNetwork()
        purgeAvatarCache()
        // 风控告警统一走健康检查那条静音通知渠道（同样受「健康提醒」开关控制）
        RiskControl.notify = { title, detail -> notifyHealth(HealthLevel.WARN, title, detail) }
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

    private fun watchNetwork() {
        quietly {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    netEpochNum.incrementAndGet()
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TEST_EVENT -> {
                // 测试提醒：延迟 5 秒发，用户这时正好退到桌面，才能看到横幅
                scope.launch {
                    delay(5_000)
                    notifyEventPreview()
                    if (sessions.isEmpty()) stopSelf()
                }
                return START_NOT_STICKY
            }
        }

        startForeground(NOTIF_ID, buildNotification("启动中…"))

        // 没带房间号的动作：优先作用在「界面正在看/正在监听的那个房间」（Prefs.webRid 是界面维护的唯一当前房间），
        // 再看会话里有没有聚焦的房间。多房间后新界面一律显式带 rid，这条只是老入口的兜底。
        val rid = intent?.getStringExtra(EXTRA_RID)?.trim()?.ifBlank { null }
            ?: Prefs.webRid.ifBlank { SessionHub.focusRid.value }

        // 系统把服务重新拉起来时没有 intent（START_STICKY）：按上次的监听列表逐个还原，
        // 这是多房间能扛住「后台被杀」的关键，不能只恢复 Prefs.webRid 一个
        if (intent == null) {
            restoreWatching("服务被重新启动")
            ensureTicker()
            return START_STICKY
        }

        // 打开 App 时：设置里「保持上次监听状态」开着，就把上次的监听列表接着跑
        if (intent.action == ACTION_RESTORE) {
            restoreWatching("打开 App 时")
            ensureTicker()
            return START_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                // 多房间时通知栏按钮是「全部停止监听」（传 ALL_ROOMS），
                // 单房间就直接收工；老入口只带一个房间号时只停那一个
                if (rid == ALL_ROOMS || sessions.size <= 1) stopAll() else stopRoom(rid)
            }
            ACTION_STOP_RECORD -> {
                when {
                    rid == ALL_ROOMS && sessions.isNotEmpty() ->
                        sessions.values.forEach { it.requestStopRecording() }
                    rid == ALL_ROOMS -> AppState.log("当前没有在录制")
                    else -> {
                        val s = sessions[rid]
                        if (s != null) s.requestStopRecording() else AppState.log("当前没有在录制")
                    }
                }
                updateNotification()
            }
            ACTION_REFRESH -> {
                // 会话自己会记「手动刷新：跳过等待，立即重跑一轮」（带房间前缀），这里不再重复记
                sessions[rid]?.requestRefresh()
            }
            ACTION_START_RECORD -> startRoom(rid, true)
            ACTION_ROOM_SETTINGS -> {
                sessions[rid]?.applyRoomSettings(
                    pollSec = intent.getIntExtra(EXTRA_POLL, Prefs.pollSecOf(rid)),
                    loop = intent.getBooleanExtra(EXTRA_LOOP, Prefs.loopOf(rid)),
                    autoRec = intent.getBooleanExtra(EXTRA_AUTO, Prefs.autoRecordOf(rid))
                )
                // 只是改设置：没有会话就没什么可做的，别顺手把服务拉起来挂着
                if (sessions.isEmpty()) finishService()
            }
            ACTION_DROP_ROOM -> {
                sessions.remove(rid)?.let {
                    it.requestStop()
                    it.dispose()
                }
                SessionHub.remove(rid)
                // 房间被删掉，风控计数也一起忘掉，别让统计表一直涨
                RiskControl.forget(rid)
                if (sessions.isEmpty()) finishService() else updateNotification()
            }
            ACTION_START, null -> startRoom(rid, false)
            else -> startRoom(rid, false)
        }
        ensureTicker()
        return START_STICKY
    }

    /** 服务被系统重拉 / 打开 App（保持上次监听状态）：把上次还在监听的房间按列表恢复
     *  （不含「是否在录制」——录制需用户在场或由房间的「开播自动录制」决定） */
    private fun restoreWatching(reason: String) {
        val rids = Prefs.watchingRids().take(maxRooms)
        if (rids.isEmpty()) {
            AppState.log("$reason，但没有需要恢复的监听")
            finishService()
            return
        }
        AppState.log("$reason，恢复 ${rids.size} 个房间的监听")
        rids.forEach { startRoom(it, false) }
    }

    /** 起一个房间的会话；已有会话就直接唤醒，房间数到上限只提示不再动别的房间 */
    private fun startRoom(rid: String, withRecord: Boolean) {
        if (rid.isBlank()) {
            AppState.log("房间号为空，无法监听")
            if (sessions.isEmpty()) finishService()
            return
        }
        val exist = sessions[rid]
        if (exist != null) {
            exist.start(withRecord)
            SessionHub.setFocus(rid)
            updateNotification()
            return
        }
        // 到上限就拒绝：多房间之后「新增」是真新增，不能像单房间那样悄悄替掉别人正在录的房间
        if (sessions.size >= maxRooms) {
            AppState.notifyUser("最多同时监听 $maxRooms 个直播间，先停一个再加")
            if (sessions.isEmpty()) finishService()
            return
        }
        stopping = false
        acquireLocks()
        val st = SessionHub.ensure(
            rid,
            nick = Prefs.cachedNick(rid),
            avatar = RoomCache.avatar(rid)
        )
        val session = RoomSession(rid, this)
        sessions[rid] = session
        Prefs.addWatchingRid(rid)
        SessionHub.setFocus(rid)
        SessionHub.patch(rid) { st.copy(status = "启动中") }
        sealLeftovers()
        session.start(withRecord)
        updateNotification()
    }

    /** 停掉一个房间（还有别的房间在跑时） */
    private fun stopRoom(rid: String) {
        val s = sessions.remove(rid) ?: return
        Prefs.removeWatchingRid(rid)
        // 收尾日志由 RoomSession.requestStop 自己记一条就够了，这里不再重复
        s.requestStop()
        scope.launch {
            withTimeoutOrNull(30_000) { while (s.isRunning()) delay(200) }
            waitSeals()
            s.dispose()
            if (sessions.isEmpty()) finishService() else updateNotification()
        }
    }

    /** 全部停止：等每个房间收尾、等封片跑完，再退出服务 */
    private fun stopAll() {
        if (stopping) return
        stopping = true
        if (sessions.isEmpty()) {
            finishService()
            return
        }
        sessions.values.forEach { it.requestStop() }
        AppState.log("正在停止：等待当前分段封片")
        updateNotification()
        scope.launch {
            var waited = 0L
            while (waited < 30_000 && sessions.values.any { it.isRunning() }) {
                delay(200)
                waited += 200
            }
            waitSeals()
            sessions.values.forEach { it.dispose() }
            sessions.clear()
            Prefs.setWatchingRids(emptyList())
            finishService()
        }
    }

    /** 等封片队列跑空：200MB 转封装大约几十秒，给足 3 分钟 */
    private suspend fun waitSeals() {
        var waited = 0L
        while (pendingSeals.get() > 0 && waited < 180_000) {
            delay(500)
            waited += 500
        }
    }

    private fun finishService() {
        releaseLocks()
        tickerJob?.cancel()
        tickerJob = null
        quietly { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(EVENT_ID) }
        AppState.status.value = "已停止"
        AppState.log("已停止监听")
        quietly { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun ensureTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (true) {
                // 录制中通知要跟着「已录时长/已写大小」走，1 秒一跳；平时 20 秒刷一次就够
                delay(if (SessionHub.rooms.value.any { it.recording }) 1_000 else 20_000)
                if (sessions.isEmpty() && stopping) break
                updateNotification()
            }
        }
    }

    override fun onDestroy() {
        stopping = true
        sessions.values.forEach {
            it.requestStop()
            it.dispose()
        }
        sessions.clear()
        // 拿掉告警出口，避免服务销毁后还往已经结束的通知栏塞东西
        RiskControl.notify = null
        unwatchNetwork()
        releaseLocks()
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 上次残留的 flv

    /** 上次被系统杀掉/装包打断时，分段只剩 .flv 没封片，这里补一次 */
    private fun sealLeftovers() {
        // 只跑一次：多个房间先后启动时别重复扫
        if (sealScanStarted) return
        sealScanStarted = true
        val since = System.currentTimeMillis() - LEFTOVER_MAX_AGE_MS
        scope.launch(Dispatchers.IO) {
            val root = Archive.root()
            if (!root.exists()) return@launch
            // 只补最近一天的：更早的残片要么是早就处理过的，要么结构已经坏掉，
            // 实测一段 12-26 的 669KB 旧残片会让 MediaMuxer 卡死，把整条补封流程堵住
            val olds = root.walkTopDown()
                .filter { it.isFile && it.extension == "flv" && it.lastModified() >= since }
                .toList()
            var sealed = 0
            for (f in olds) {
                if (f.length() < 200_000) {
                    quietly { f.delete() }
                    continue
                }
                val mp4 = File(f.parentFile, f.nameWithoutExtension + ".mp4")
                if (mp4.exists()) continue
                // 走统一的封片入口：带看门狗，不会因为一个坏文件把这里拖住
                seal(f)
                sealed++
            }
            if (sealed > 0) AppState.log("开始补封上次残留片段 $sealed 个")
        }
    }

    @Volatile
    private var sealScanStarted = false

    // ---------------------------------------------------------------- 锁

    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF 在新系统等价于 FULL，但旧机仍需它
    private fun acquireLocks() {
        if (wakeLock?.isHeld == true) return
        quietly {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "livemonitor:record").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L)
            }
        }
        quietly {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "livemonitor:wifi").apply {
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
    private fun notifyEvent(live: Boolean, st: RoomState) {
        if (live && !Prefs.notifyLive) return
        if (!live && !Prefs.notifyOffline) return

        val rid = st.rid
        val nick = st.nick.trim().ifBlank { Prefs.cachedNick(rid) }.ifBlank { "主播" }
        val text = if (live) {
            "$nick 正在直播 ｜ ${st.title.ifBlank { "点击进入面板" }} ｜ ${RoomId.display(rid)}"
        } else {
            "$nick 已下播 ｜ ${RoomId.display(rid)}"
        }
        postEvent(
            rid = rid,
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
            rid = "_test",
            title = "测试提醒 · 星曦向荣直播监听",
            text = "看到这条横幅 + 听到提示音 + 手机震动，说明开播提醒通着。当前房间 " +
                Prefs.webRid.ifBlank { "未添加" }.let {
                    if (it == "未添加") it else "${RoomId.platform(it).label} ${RoomId.raw(it)}"
                },
            logLabel = "已发送测试提醒"
        )
    }

    /** 发提醒通知 + 响铃 + 震动，开播/下播/测试三条路径共用 */
    private fun postEvent(rid: String, title: String, text: String, logLabel: String) {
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
            // 新通知发出去以后再把「本房间」上一条提醒撤掉，别的房间那条不动。
            val newId = eventSeq.incrementAndGet()
            val oldId = lastEventIds.put(rid, newId) ?: 0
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
    private fun contentText(st: RoomState): String = when {
        // 录制中：已录时长 + 已写大小，口径和 PC 面板「已录制 00:12 ｜ 12.3 MB」一致
        st.recording -> "录制中 · ${durText(st.recMs)} · 已写 ${sizeText(st.bytes)} · ${st.quality}"
        st.living -> "直播中（未录制） · ${st.quality} · ${st.rid}"
        st.monitoring -> "等待开播 · ${st.rid}"
        else -> "已停止"
    }

    /** 一个房间一行，多房间时的通知展开式 */
    private fun roomLine(st: RoomState): String {
        val who = st.nick.ifBlank { st.rid }
        return when {
            st.recording -> "$who · 录制中 ${durText(st.recMs)} · ${sizeText(st.bytes)} · ${st.quality}"
            // 在播但录不了：说明是排队等录制名额，不是用户没点录制
            st.living && st.recWait -> "$who · 直播中未录制 · 排队等录制名额"
            st.living -> "$who · 直播中未录制 · ${st.quality}"
            st.monitoring -> "$who · 等待开播"
            else -> "$who · 已停止"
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

    private fun buildNotification(text: String): Notification {
        val rooms = SessionHub.rooms.value
        // 通知里只留活着的房间，且「在录的排前面」：下拉通知栏第一眼要看到正在写盘的那路
        val active = rooms
            .filter { it.monitoring || it.recording }
            .sortedWith(
                compareByDescending<RoomState> { it.recording }
                    .thenByDescending { it.living }
                    .thenBy { it.rid }
            )
        val focus = SessionHub.byRid(SessionHub.focusRid.value) ?: active.firstOrNull() ?: rooms.firstOrNull()
        val recs = active.filter { it.recording }
        val multi = active.size > 1

        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // 停止监听：多房间时一定是「全部停止」，单房间就是这一个
        val stopAllTarget = multi || active.isEmpty()
        val stopIntent = Intent(this, MonitorService::class.java).setAction(ACTION_STOP)
            .putExtra(EXTRA_RID, if (stopAllTarget) ALL_ROOMS else active.first().rid)
        val stop = PendingIntent.getService(
            this, 2, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // 停止录制：只有一路在录就停那一路（大概率就是用户想停的），多路在录才停全部
        val recTargetRid = when {
            recs.size > 1 -> ALL_ROOMS
            recs.size == 1 -> recs.first().rid
            else -> focus?.rid.orEmpty()
        }
        val stopRecIntent = Intent(this, MonitorService::class.java).setAction(ACTION_STOP_RECORD)
            .putExtra(EXTRA_RID, recTargetRid)
        val stopRec = PendingIntent.getService(
            this, 3, stopRecIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // 标题：单房间带主播昵称（锁屏/下拉一眼知道在录谁）；多房间只报路数
        val title = when {
            multi -> "星曦向荣直播监听 · ${active.size} 个直播间"
            focus == null -> "星曦向荣直播监听"
            focus.nick.isBlank() -> "星曦向荣直播监听"
            else -> {
                val short = if (focus.nick.length > 12) focus.nick.take(12) + "…" else focus.nick
                "星曦向荣直播监听 · $short"
            }
        }
        // 收起态一行要能看清"有没有在录、录了多久、多大"：
        // 多房间且有录制时给「N 个直播间 · x 路录制 · 时长 · 已写大小」，没有录制才列房间名
        val brief = if (multi) {
            if (recs.isEmpty()) {
                // 名字最多列 3 个，剩下的折成「等 N 个」，别让收起态溢出成三行
                val names = active.map { it.nick.ifBlank { it.rid } }
                if (names.size <= 3) names.joinToString(" ｜ ")
                else names.take(3).joinToString(" ｜ ") + " 等 ${names.size} 个"
            } else {
                // 时长取最长的那一路，大小是所有在录房间的合计
                "${active.size} 个直播间 · ${recs.size} 路录制 · " +
                    "${durText(recs.maxOf { it.recMs })} · 已写 ${sizeText(recs.sumOf { it.bytes })}"
            }
        } else text
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(brief)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (multi) {
            val style = NotificationCompat.InboxStyle()
            active.take(6).forEach { style.addLine(roomLine(it)) }
            if (active.size > 6) style.setSummaryText("另有 ${active.size - 6} 个房间")
            builder.setStyle(style)
        }
        if (recs.isNotEmpty()) {
            builder.addAction(0, if (recs.size > 1) "停止全部录制" else "停止录制", stopRec)
        }
        builder.addAction(0, if (stopAllTarget) "全部停止监听" else "停止监听", stop)
        return builder.build()
    }

    private fun updateNotification() {
        quietly {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val focus = SessionHub.byRid(SessionHub.focusRid.value)
                ?: SessionHub.rooms.value.firstOrNull()
            nm.notify(NOTIF_ID, buildNotification(focus?.let { contentText(it) } ?: "已停止"))
        }
    }
}
