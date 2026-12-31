package cn.zhangheng.livemonitor.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.zhangheng.livemonitor.ArchiveActivity
import cn.zhangheng.livemonitor.PlayActivity
import cn.zhangheng.livemonitor.SettingsActivity
import cn.zhangheng.livemonitor.WebFallbackActivity
import cn.zhangheng.livemonitor.core.AppState
import cn.zhangheng.livemonitor.core.LivePlatform
import cn.zhangheng.livemonitor.core.Prefs
import cn.zhangheng.livemonitor.core.Quality
import cn.zhangheng.livemonitor.core.RoomCache
import cn.zhangheng.livemonitor.core.RoomId
import cn.zhangheng.livemonitor.core.RoomInput
import cn.zhangheng.livemonitor.core.RoomLauncher
import cn.zhangheng.livemonitor.core.RoomProbe
import cn.zhangheng.livemonitor.core.RoomState
import cn.zhangheng.livemonitor.core.SessionHub
import cn.zhangheng.livemonitor.core.StreamSpec
import cn.zhangheng.livemonitor.health.HealthMonitor
import cn.zhangheng.livemonitor.service.MonitorService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/**
 * 首页与 PC 端「直播监听面板」保持同一套视觉：
 * 页头（图标 + 直播监听面板 + 副标题 + 状态胶囊）→ 三张统计卡 → 工具条 →
 * 分组标题（直播房间 / 离线房间）→ 房间卡片（头像 / 封面 / 指标 / 录制状态条 / 按钮）→ 运行日志。
 */
@Composable
fun HomeScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rid by remember { mutableStateOf(Prefs.webRid) }
    var showAdd by remember { mutableStateOf(false) }
    // 输入框里放原始内容（房间号 / 链接 / 分享口令都行），提交时再解析成房间号
    var draftInput by remember { mutableStateOf("") }
    // 这次要加哪个平台：只影响「纯数字房间号」的解释，链接/短链/口令按域名自动判定；
    // 点「新增」时按当前房间的平台预选，用户手动切过就保留他的选择
    var addPlatform by remember { mutableStateOf(LivePlatform.DOUYIN) }
    var parsing by remember { mutableStateOf(false) }
    // 解析失败（短链失效、作品链接、网络不通）具体原因，直接显示在对话框里
    var parseError by remember { mutableStateOf("") }
    // 运行日志默认折叠，点标题展开；状态放这儿，滚出屏幕也不丢
    var logsOpen by remember { mutableStateOf(false) }
    // 健康总览弹窗（汇总所有房间）+ 默认展开哪个房间；房间设置（空串 = 不显示）
    var healthOpen by remember { mutableStateOf(false) }
    var healthRid by remember { mutableStateOf("") }
    var settingsRid by remember { mutableStateOf("") }
    // 待确认移除的房间（空串 = 不弹确认）
    var removeRid by remember { mutableStateOf("") }

    // 多房间：卡片区直接按这份列表渲染，几张卡片就是几个房间
    val rooms by SessionHub.rooms.collectAsState()

    val status by AppState.status.collectAsState()
    val living by AppState.living.collectAsState()
    val recording by AppState.recording.collectAsState()
    val recordWanted by AppState.recordWanted.collectAsState()
    val aRouteFailed by AppState.aRouteFailed.collectAsState()
    val monitoring by AppState.monitoring.collectAsState()
    val bytes by AppState.bytes.collectAsState()
    val recMs by AppState.recMs.collectAsState()
    val quality by AppState.quality.collectAsState()
    val spec by AppState.spec.collectAsState()
    val logs by AppState.logs.collectAsState()
    val sessionDir by AppState.sessionDir.collectAsState()
    val nick by AppState.nickName.collectAsState()
    val title by AppState.title.collectAsState()
    val online by AppState.online.collectAsState()
    val totalUser by AppState.totalUser.collectAsState()
    val likes by AppState.likes.collectAsState()
    val startAt by AppState.startAt.collectAsState()
    val coverPath by AppState.coverPath.collectAsState()
    val cover by AppState.cover.collectAsState()
    val avatar by AppState.avatar.collectAsState()
    val curRid by AppState.webRid.collectAsState()
    val pollSec by AppState.pollSec.collectAsState()
    // 最近监听记录走 AppState，服务补到昵称、清空记录都能实时反映到对话框
    val recents by AppState.recents.collectAsState()
    // 卡片上的「更新于」+ 手动刷新按钮
    val lastRefreshAt by AppState.lastRefreshAt.collectAsState()
    // 健康检查：后台每 15 秒体检一次的结果，卡片健康条 / 汇总弹窗共用
    // 每个房间一份，分区标题上的胶囊读"所有房间"的汇总（见 healthChipOf）
    // 指纹提示：房间数/录制路数到上限、服务端拒绝等一次性提示，收到就弹 Toast
    val notice by AppState.notice.collectAsState()
    LaunchedEffect(notice?.id) {
        val n = notice ?: return@LaunchedEffect
        Toast.makeText(ctx, n.text, Toast.LENGTH_LONG).show()
        AppState.consumeNotice(n.id)
    }

    // 「已录制 时长」用 AppState.recMs（服务每秒更新），这里不再自己起秒表
    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        // 设置页改过的刷新间隔先在界面上生效，别等下一轮探测
        AppState.pollSec.value = Prefs.pollSec
        // 上次监听过的房间（可能不止一个）先铺到列表里：昵称/头像用缓存，状态是未监听
        val watching = Prefs.watchingRids()
        val saved = watching.ifEmpty {
            listOf(Prefs.webRid).filter { it.isNotBlank() }
        }
        saved.forEach { RoomCache.restoreIntoRoom(it) }
        // 「保持上次监听状态」（设置 → 后台运行，默认开）：服务已经不在跑（重装/强停/关机后打开 App）
        // 就按上次的监听列表自动接着盯上，免得每次打开都是一排「未监听」要手动点
        if (Prefs.restoreWatch && watching.isNotEmpty() &&
            SessionHub.rooms.value.none { it.monitoring }
        ) {
            MonitorService.restoreAll(ctx)
        }
    }

    // 打开「新增监听」对话框时重读一次最近记录，保证看到的是最新的昵称
    LaunchedEffect(showAdd) {
        AppState.syncRecents()
    }

    /** 房间数到上限就先提醒，别让用户点了没反应（多房间后不再是"悄悄替换"） */
    fun roomLimitBlocked(): Boolean {
        val watching = SessionHub.rooms.value.count { it.monitoring }
        val max = Prefs.maxRooms
        if (watching >= max) {
            Toast.makeText(ctx, "最多同时监听 $max 个直播间，先停一个再加", Toast.LENGTH_LONG).show()
            return true
        }
        return false
    }

    // 页头胶囊按"所有房间"聚合：有房间在录就是录制中（多路时带路数），
    // 不能只看聚焦房间——不然一屋子在录、页头却写「已停止」，看着像服务挂了
    val recCount = rooms.count { it.recording }
    val anyLive = rooms.any { it.living }
    val anyMon = rooms.any { it.monitoring }
    val statusText = when {
        recCount > 1 -> "录制中 · $recCount 路"
        recCount == 1 -> "录制中"
        anyLive -> "直播中"
        anyMon -> "监听中"
        else -> "已停止"
    }
    val statusColor = when {
        recCount > 0 -> Panel.Danger
        anyLive -> Panel.Ok
        anyMon -> Panel.Primary
        else -> Panel.Muted
    }
    val statusBg = when {
        recCount > 0 -> Panel.SoftDanger
        anyLive -> Panel.SoftOk
        anyMon -> Panel.SoftPrimary
        else -> Panel.SoftGray
    }

    Scaffold(
        containerColor = Panel.Bg,
        topBar = {
            PanelHeader(
                statusText = statusText,
                statusColor = statusColor,
                statusBg = statusBg,
                onSettings = { ctx.startActivity(Intent(ctx, SettingsActivity::class.java)) }
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .background(Panel.Bg)
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item { Spacer(Modifier.height(10.dp)) }

            // ---------------- 顶部统计（监听房间 / 正在直播 / 正在录制）----------------
            // 三个数字按「所有房间」算，放在一张卡里一行排开：比三张卡省一半高度，窄屏也不会折行
            item {
                StatBar(
                    monitoring = rooms.count { it.monitoring },
                    living = rooms.count { it.living },
                    recording = rooms.count { it.recording }
                )
            }

            // ---------------- 工具条 ----------------
            item {
                PanelCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // 存储权限 / 电池优化 / 开播提醒都挪进设置页了（顶栏「设置」），这里只留主操作
                        PrimaryButton("＋ 新增直播监听", Modifier.fillMaxWidth()) {
                            // 已有房间号就预填（只填纯号，平台跟着当前房间预选），方便改成别的直播间
                            draftInput = RoomId.raw(rid)
                            addPlatform = RoomId.platform(rid)
                            parseError = ""
                            showAdd = true
                        }
                    }
                }
            }

            // ---------------- 房间列表（和 PC 面板一样分「直播房间 / 离线房间」两组） ----------------
            if (rooms.isEmpty()) {
                item {
                    PanelCard {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 26.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("还没有直播间", fontSize = 12.sp, color = Panel.Sub)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "点上面「新增直播监听」填抖音直播间号、链接或分享口令",
                                fontSize = 10.sp,
                                color = Panel.Muted
                            )
                        }
                    }
                }
            }
            // 排序口径和 PC 面板一致：在录 → 排队等录制 → 等开播录制 → 在播 → 监听中 → 未监听。
            // sortedBy 是稳定排序，同一档里保持添加顺序，不会来回跳
            val ordered = rooms.sortedBy { roomRank(it) }
            val liveRooms = ordered.filter { it.living || it.recording }
            val idleRooms = ordered.filterNot { it.living || it.recording }
            // 分区标题上的健康胶囊是"所有房间"的汇总，点开也是同一份汇总弹窗
            val allChip = healthChipOf(rooms)

            // 一张卡片的渲染：两组共用，避免两处写两遍
            val renderCard: @Composable (RoomState) -> Unit = { st ->
                // 卡片上的刷新按钮是"这张卡片"的局部状态，别让两个房间互相点不动
                var refreshing by remember(st.rid) { mutableStateOf(false) }
                RoomCard(
                    nick = st.nick.ifBlank { "等待识别主播" },
                    rid = st.rid,
                    title = st.title,
                    online = st.online,
                    totalUser = st.totalUser,
                    likes = st.likes,
                    living = st.living,
                    recording = st.recording,
                    recordWanted = st.recordWanted,
                    monitoring = st.monitoring,
                    quality = st.quality,
                    spec = st.spec,
                    status = st.status,
                    bytes = st.bytes,
                    recMs = st.recMs,
                    startAt = st.startAt,
                    sessionDir = st.sessionDir,
                    coverPath = st.coverPath,
                    cover = st.cover,
                    avatar = st.avatar,
                    pollSec = st.pollSec,
                    autoRec = st.autoRec,
                    recWait = st.recWait,
                    riskPaused = st.riskPaused,
                    riskRemainSec = st.riskRemainSec,
                    riskReason = st.riskReason,
                    onStartMonitor = start@{
                        if (roomLimitBlocked()) return@start
                        rid = st.rid
                        Prefs.webRid = st.rid
                        SessionHub.setFocus(st.rid)
                        MonitorService.start(ctx, st.rid)
                    },
                    onStopMonitor = { MonitorService.stop(ctx, st.rid) },
                    onToggleRecord = {
                        rid = st.rid
                        Prefs.webRid = st.rid
                        SessionHub.setFocus(st.rid)
                        if (st.recordWanted) MonitorService.stopRecord(ctx, st.rid)
                        else MonitorService.startRecord(ctx, st.rid)
                    },
                    onOpenDir = {
                        SessionHub.setFocus(st.rid)
                        Prefs.webRid = st.rid
                        ctx.startActivity(Intent(ctx, ArchiveActivity::class.java))
                    },
                    onEnterRoom = { RoomLauncher.openLive(ctx, st.rid) },
                    onPurePlay = {
                        SessionHub.setFocus(st.rid)
                        ctx.startActivity(PlayActivity.intent(ctx, st.rid))
                    },
                    aRouteFailed = st.aRouteFailed,
                    onFallback = {
                        // 带着这张卡片的房间号进去：兜底抓到的流只落到这个房间上
                        ctx.startActivity(WebFallbackActivity.intent(ctx, st.rid))
                    },
                    lastRefreshAt = st.lastRefreshAt,
                    refreshing = refreshing,
                    health = st.health,
                    onOpenHealth = {
                        // 从卡片进来：汇总弹窗直接展开这一间，其余收起
                        healthRid = st.rid
                        healthOpen = true
                    },
                    onOpenSettings = { settingsRid = st.rid },
                    onRemoveRoom = {
                        // 移除 = 停掉这个房间并把它从列表里拿掉（未监听态才给这个入口）；
                        // 先弹一次确认，别让人手滑点掉一个已经配好频率/自动录制的卡片
                        removeRid = st.rid
                    },
                    onRefresh = refresh@{
                        if (refreshing) return@refresh
                        refreshing = true
                        scope.launch {
                            if (st.monitoring) {
                                // 监听中：让这个房间的会话跳过本轮等待，立刻重跑（和 PC 端「刷新该房间」一个意思）
                                val before = st.lastRefreshAt
                                MonitorService.refresh(ctx, st.rid)
                                withTimeoutOrNull(8_000L) {
                                    SessionHub.rooms.first { list ->
                                        (list.firstOrNull { it.rid == st.rid }?.lastRefreshAt ?: 0L) > before
                                    }
                                }
                            } else {
                                // 没开监听：只拉一次昵称/头像/封面，不动「是否在播」这类本场状态
                                val ok = RoomProbe.once(st.rid)
                                if (!ok) Toast.makeText(ctx, "刷新失败，检查网络后重试", Toast.LENGTH_SHORT).show()
                            }
                            refreshing = false
                        }
                    }
                )
            }

            if (liveRooms.isNotEmpty()) {
                item {
                    RoomSectionHeader(
                        title = "直播房间",
                        onAir = true,
                        count = liveRooms.size,
                        total = rooms.size,
                        cap = Prefs.maxRooms,
                        chip = allChip,
                        onChip = {
                            // 从分区标题进来是"全体汇总"：弹窗先只给总览，不替用户展开某一间
                            healthRid = ""
                            healthOpen = true
                        }
                    )
                }
                items(liveRooms, key = { it.rid }) { st -> renderCard(st) }
            }
            if (idleRooms.isNotEmpty()) {
                item {
                    RoomSectionHeader(
                        title = "离线房间",
                        onAir = false,
                        count = idleRooms.size,
                        total = rooms.size,
                        cap = Prefs.maxRooms,
                        chip = allChip,
                        onChip = {
                            healthRid = ""
                            healthOpen = true
                        }
                    )
                }
                items(idleRooms, key = { it.rid }) { st -> renderCard(st) }
            }

            // ---------------- 运行日志 ----------------
            // 默认折叠，只露标题 + 条数；展开后是固定高度的小窗口，内部自己滚，默认停最新一条
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { logsOpen = !logsOpen }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "运行日志",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Panel.Text
                            )
                            Spacer(Modifier.weight(1f))
                            Text("${logs.size} 条", fontSize = 9.sp, color = Panel.Muted)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (logsOpen) "▾" else "▸",
                                fontSize = 10.sp,
                                color = Panel.Muted
                            )
                        }

                        if (logsOpen) {
                            HorizontalDivider(color = Panel.Line)
                            if (logs.isEmpty()) {
                                Text(
                                    "暂无日志",
                                    fontSize = 10.sp,
                                    color = Panel.Muted,
                                    modifier = Modifier.padding(12.dp)
                                )
                            } else {
                                val listState = rememberLazyListState()
                                // 展开、来新日志都贴到底部（日志是旧的在上、新的在下）
                                LaunchedEffect(logsOpen, logs.size) {
                                    listState.scrollToItem(logs.lastIndex)
                                }
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(172.dp)
                                ) {
                                    LazyColumn(
                                        state = listState,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(horizontal = 12.dp, vertical = 6.dp)
                                    ) {
                                        items(logs.size) { i ->
                                            Text(
                                                logs[i],
                                                fontSize = 10.sp,
                                                color = Panel.Sub,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    // 真正落地「新增/开始监听」：写 prefs、记日志、把监听交给服务（同一个房间就是重开一轮）
    fun switchRoom(id: String, prev: String) {
        val from = AppState.nickName.value.ifBlank { prev }
        rid = id
        Prefs.webRid = id
        Prefs.pushRecent(id, Prefs.cachedNick(id))
        when {
            prev.isBlank() -> AppState.log("新增监听：$id")
            prev == id -> AppState.log("监听直播间未变：$id")
            else -> AppState.log("切换直播间：$from → ${RoomId.display(id)}")
        }
        if (prev == id && prev.isNotBlank()) {
            Toast.makeText(ctx, "已经是这个直播间，已重新开始监听", Toast.LENGTH_SHORT).show()
        }
        // 带上房间号：多房间后服务不再靠"界面上正在看的房间"猜目标
        MonitorService.start(ctx, id)
    }

    /** 房间数到上限就先提醒，别让用户点了没反应 */
    if (showAdd) {
        // 最近监听来自 AppState.recents：服务补到昵称、点「清空」都会实时刷新列表
        // 多房间之后「新增」就是真新增：同房间号等于重开一轮，房间数到上限才拦
        val hasRoom = SessionHub.rooms.value.isNotEmpty() || Prefs.webRid.isNotBlank()
        val watching = SessionHub.rooms.value.count { it.monitoring }
        val maxRooms = Prefs.maxRooms
        val warnText = when {
            !hasRoom -> ""
            watching >= maxRooms -> "已经同时监听 $watching 个直播间，达到上限 $maxRooms。要加新的，请先停掉其中一个。"
            else -> "已监听 $watching / $maxRooms 个。可以再添加，多个直播间会同时监听、各自独立设置。"
        }
        val confirmText = "开始监听"
        AlertDialog(
            onDismissRequest = { if (!parsing) showAdd = false },
            title = { Text("新增直播监听") },
            text = {
                Column {
                    if (warnText.isNotBlank()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (recording) Panel.SoftWarn else Panel.SoftPrimary)
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                        ) {
                            Text(
                                warnText,
                                fontSize = 10.sp,
                                color = if (recording) Panel.Warn else Panel.Primary
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    // 平台：抖音 / 哔哩哔哩。纯数字房间号两个平台都可能有（比如 12345），所以先选平台，
                    // 链接/短链/口令则按链接里的域名自动识别，不受这个选择影响
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("平台", fontSize = 11.sp, color = Panel.Text, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(8.dp))
                        PlatformChip("抖音", addPlatform == LivePlatform.DOUYIN) {
                            addPlatform = LivePlatform.DOUYIN
                        }
                        Spacer(Modifier.width(6.dp))
                        PlatformChip("哔哩哔哩", addPlatform == LivePlatform.BILIBILI) {
                            addPlatform = LivePlatform.BILIBILI
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            if (addPlatform == LivePlatform.DOUYIN) "抖音直播间" else "哔哩哔哩直播间",
                            fontSize = 9.sp,
                            color = Panel.Muted
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        when (addPlatform) {
                            LivePlatform.DOUYIN ->
                                "填抖音直播间号，或者直接粘贴抖音直播间链接、v.douyin.com 分享短链、" +
                                    "抖音 App 分享口令（一整段带链接的文字），会自动认出房间号。"

                            LivePlatform.BILIBILI ->
                                "填哔哩哔哩直播间号，或者直接粘贴 live.bilibili.com 直播间链接、b23.tv 分享短链、" +
                                    "哔哩哔哩 App 分享文案，会自动认出房间号。"
                        },
                        fontSize = 12.sp,
                        color = Panel.Muted
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = draftInput,
                        onValueChange = {
                            draftInput = it.take(600)
                            parseError = ""
                        },
                        label = {
                            Text(
                                if (addPlatform == LivePlatform.DOUYIN) "抖音直播间号 / 链接 / 口令"
                                else "哔哩哔哩直播间号 / 链接 / 短链"
                            )
                        },
                        // 空的时候只给说明，不放示例房间号：清空后留一串数字看着像已经填好了
                        placeholder = {
                            Text(
                                if (addPlatform == LivePlatform.DOUYIN)
                                    "粘贴抖音直播间链接或分享口令，也可以直接输房间号"
                                else "粘贴哔哩哔哩直播间链接或 b23.tv 短链，也可以直接输房间号"
                            )
                        },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (parsing) {
                        Spacer(Modifier.height(8.dp))
                        Text("正在解析链接…", fontSize = 10.sp, color = Panel.Primary)
                    }
                    if (parseError.isNotBlank() && !parsing) {
                        Spacer(Modifier.height(8.dp))
                        Text(parseError, fontSize = 10.sp, color = Panel.Danger)
                    }
                    // 最近监听过的主播：点一条直接填进输入框，省得重新找链接
                    if (recents.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "最近监听",
                                fontSize = 11.sp,
                                color = Panel.Text,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("点一条直接填入", fontSize = 9.sp, color = Panel.Muted)
                            Spacer(Modifier.weight(1f))
                            val count = recents.size
                            Box(
                                modifier = Modifier
                                    .height(22.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.White)
                                    .border(1.dp, Panel.Line, RoundedCornerShape(6.dp))
                                    .clickable {
                                        Prefs.clearRecent()
                                        Toast.makeText(ctx, "已清空 $count 条最近监听记录", Toast.LENGTH_SHORT).show()
                                    }
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("清空记录", fontSize = 9.sp, color = Panel.Muted)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 150.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, Panel.Line, RoundedCornerShape(8.dp))
                                .verticalScroll(rememberScrollState())
                        ) {
                            recents.forEachIndexed { idx, r ->
                                // 多房间并行之后「当前」这个说法不成立了：改成显示这条记录自己的状态，
                                // 一眼能看出哪个还开着监听、哪个正在录
                                val st = SessionHub.rooms.value.firstOrNull { it.rid == r.rid }
                                val tag = when {
                                    st?.recording == true -> "录制中" to Panel.Warn
                                    st?.monitoring == true -> "监听中" to Panel.Ok
                                    else -> null
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            // 填纯房间号并把平台切过去：哔哩哔哩记录填 bili:xxx 看着别扭，也难再编辑
                                            draftInput = RoomId.raw(r.rid)
                                            addPlatform = RoomId.platform(r.rid)
                                            parseError = ""
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        // 记录里没昵称时退回房间缓存里的名字（识别过一次就有了），最后才显示「未识别主播」
                                        r.nick.ifBlank { Prefs.cachedNick(r.rid) }.ifBlank { "未识别主播" },
                                        fontSize = 11.sp,
                                        color = Panel.Text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (tag != null) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(tag.first, fontSize = 9.sp, color = tag.second)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(RoomId.platform(r.rid).label, fontSize = 9.sp, color = Panel.Muted)
                                    Spacer(Modifier.width(4.dp))
                                    Text(RoomId.raw(r.rid), fontSize = 10.sp, color = Panel.Muted)
                                    // 单条删除：点这一下只删这条记录，不会把它填进输入框
                                    Spacer(Modifier.width(4.dp))
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(RoundedCornerShape(4.dp))
                                            .clickable {
                                                Prefs.removeRecent(r.rid)
                                                Toast.makeText(
                                                    ctx,
                                                    "已删除最近监听：${r.nick.ifBlank { Prefs.cachedNick(r.rid) }.ifBlank { RoomId.display(r.rid) }}",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("✕", fontSize = 11.sp, color = Panel.Muted)
                                    }
                                }
                                if (idx != recents.lastIndex) {
                                    HorizontalDivider(color = Panel.Line, thickness = 1.dp)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val input = draftInput.trim()
                        // 空输入不禁用按钮，直接提示：禁用态在这台平板上曾出现「填了号但按钮一直是灰的」，
                        // 用户看不到任何原因，比报错更难受
                        if (input.isEmpty()) {
                            parsing = true
                            parseError = if (addPlatform == LivePlatform.DOUYIN) {
                                "请先填抖音直播间号，或者粘贴直播间链接、分享口令"
                            } else {
                                "请先填哔哩哔哩直播间号，或者粘贴直播间链接、b23.tv 短链"
                            }
                            parsing = false
                            return@TextButton
                        }
                        scope.launch {
                            parsing = true
                            parseError = ""
                            // try/finally 保证解析异常也不会把按钮永久留在「解析中…」
                            val r = try {
                                RoomInput.parseDetailed(input, addPlatform)
                            } catch (t: Throwable) {
                                RoomInput.Result.Fail(
                                    "解析失败：${t.message ?: t.javaClass.simpleName}，也可以直接填纯数字房间号"
                                )
                            } finally {
                                parsing = false
                            }
                            when (r) {
                                is RoomInput.Result.Fail -> {
                                    parseError = r.msg
                                    Toast.makeText(ctx, r.msg, Toast.LENGTH_LONG).show()
                                }

                                is RoomInput.Result.Ok -> {
                                    val id = r.rid
                                    val prev = Prefs.webRid
                                    // 已经有这个房间的会话就直接重开这一轮；新房间才受数量上限约束
                                    val exists = SessionHub.byRid(id)?.monitoring == true
                                    if (!exists && roomLimitBlocked()) {
                                        parseError = "最多同时监听 ${Prefs.maxRooms} 个直播间，先停一个再加"
                                        return@launch
                                    }
                                    draftInput = ""
                                    parseError = ""
                                    showAdd = false
                                    switchRoom(id, prev)
                                }
                            }
                        }
                    },
                    enabled = !parsing
                ) { Text(if (parsing) "解析中…" else confirmText) }
            },
            dismissButton = {
                TextButton(onClick = { if (!parsing) showAdd = false }) { Text("取消") }
            }
        )
    }

    // 房间设置：监听频率 / 循环监听 / 开播自动录制，每个房间各存一份
    val settingsRoom = rooms.firstOrNull { it.rid == settingsRid }
    if (settingsRoom != null) {
        RoomSettingsDialog(
            state = settingsRoom,
            onApply = { poll, loop, auto ->
                MonitorService.setRoomSettings(ctx, settingsRoom.rid, poll, loop, auto)
            },
            onDismiss = { settingsRid = "" }
        )
    }

    // 健康总览：卡片健康条、分区标题上的胶囊都开这一个弹窗，里面是所有房间的汇总
    if (healthOpen) {
        HealthOverviewDialog(
            rooms = rooms,
            initialRid = healthRid,
            onDismiss = { healthOpen = false }
        )
    }

    // 移除房间的二次确认：把会丢什么写清楚（房间设置、风控计数一起没了）
    val removeRoom = rooms.firstOrNull { it.rid == removeRid }
    if (removeRoom != null) {
        AlertDialog(
            onDismissRequest = { removeRid = "" },
            title = { Text("移除这个直播间？") },
            text = {
                Text(
                    "${removeRoom.nick.ifBlank { "房间 ${RoomId.raw(removeRoom.rid)}" }}" +
                        "（${RoomId.platform(removeRoom.rid).label} ${RoomId.raw(removeRoom.rid)}）\n\n" +
                        "移除后这个房间的监听频率、循环监听、开播自动录制这些设置会一起清掉，" +
                        "录像文件不受影响（仍在归档目录里）。\n" +
                        "想留个记录的话，下次可以不移除，只点「停止监听」。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        MonitorService.removeRoom(ctx, removeRoom.rid)
                        removeRid = ""
                    }
                ) { Text("移除", color = Panel.Danger) }
            },
            dismissButton = {
                TextButton(onClick = { removeRid = "" }) { Text("取消") }
            }
        )
    }
}

/**
 * 顶部三格统计：监听房间 / 正在直播 / 正在录制。
 * 三张独立卡并排太占高度（窄屏还会把标签挤成省略号），改成一张卡里三列 + 竖分隔线，
 * 数字在上（是 0 就压成灰色，别用彩色假装有动静），标签在下。
 */
@Composable
private fun StatBar(monitoring: Int, living: Int, recording: Int) {
    PanelCard(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatCell("监听房间", monitoring, Panel.Primary, Modifier.weight(1f))
            StatDivider()
            StatCell("正在直播", living, Panel.Ok, Modifier.weight(1f))
            StatDivider()
            StatCell("正在录制", recording, Panel.Danger, Modifier.weight(1f))
        }
    }
}

@Composable
private fun StatCell(label: String, value: Int, fg: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "$value",
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = if (value > 0) fg else Panel.Muted
        )
        Spacer(Modifier.height(1.dp))
        Text(label, fontSize = 9.sp, color = Panel.Muted, maxLines = 1)
    }
}

@Composable
private fun StatDivider() {
    Box(
        Modifier
            .width(1.dp)
            .height(26.dp)
            .background(Panel.Line)
    )
}

/** 房间分区标题：圆点 + 组名 + 健康胶囊 + 「x / 上限 个房间」 */
@Composable
private fun RoomSectionHeader(
    title: String,
    onAir: Boolean,
    count: Int,
    total: Int,
    cap: Int,
    chip: HealthChip,
    onChip: () -> Unit
) {
    Row(
        modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (onAir) Panel.Ok else Panel.Muted)
        )
        Spacer(Modifier.width(6.dp))
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
        Spacer(Modifier.width(8.dp))
        // 分区标题右侧就是健康入口（对应 PC 的 .lml-health-chip），点开当前房间的健康总览
        Tag(chip.text, chip.fg, chip.bg, 9, modifier = Modifier.clickable(onClick = onChip), dot = chip.dot)
        Spacer(Modifier.weight(1f))
        Text(
            if (onAir) "$count / $cap 个在播" else "$count / $cap 个房间",
            fontSize = 10.sp,
            color = Panel.Muted
        )
    }
}

/**
 * 房间设置：监听频率 / 循环监听 / 开播自动录制，一个房间一份。
 *
 * 这三项原来在设置页是全局的，多房间之后必须按房间来：一个房间 30 秒盯得很紧，
 * 另一个房间 300 秒省流量，全局值做不到；开播自动录制同理。
 */
@Composable
private fun RoomSettingsDialog(
    state: RoomState,
    onApply: (pollSec: Int, loop: Boolean, autoRec: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var poll by remember(state.rid) { mutableIntStateOf(state.pollSec) }
    var loop by remember(state.rid) { mutableStateOf(state.loop) }
    var auto by remember(state.rid) { mutableStateOf(state.autoRec) }
    val presets = listOf(30, 45, 60, 120, 300)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("房间设置 · ${state.nick.ifBlank { state.rid }}") },
        text = {
            Column {
                Text("监听频率", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    presets.forEach { sec ->
                        Tag(
                            "${sec}s",
                            if (poll == sec) Color.White else Panel.Sub,
                            if (poll == sec) Panel.Primary else Panel.SoftGray,
                            10,
                            modifier = Modifier.clickable { poll = sec }
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "多久探测一次房间状态，默认 60 秒，最小 30 秒。",
                    fontSize = 9.sp,
                    color = Panel.Muted
                )

                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("循环监听", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
                        Text(
                            "本场下播后继续守着等下一场；关掉则播完就停止监听。",
                            fontSize = 9.sp,
                            color = Panel.Muted
                        )
                    }
                    Switch(checked = loop, onCheckedChange = { loop = it })
                }

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("开播自动录制", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
                        Text(
                            "检测到开播就自动开始录制；同时录制最多 ${Prefs.maxRec} 路，超出的房间只监听。",                            fontSize = 9.sp,
                            color = Panel.Muted
                        )
                    }
                    Switch(checked = auto, onCheckedChange = { auto = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onApply(poll, loop, auto)
                onDismiss()
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 分区标题上的健康入口状态（对应 PC 的 .lml-health-chip） */
private data class HealthChip(
    val text: String,
    val fg: Color,
    val bg: Color,
    val dot: Color
)

private fun healthChip(health: HealthMonitor.Snapshot?, monitoring: Boolean): HealthChip = when {
    !monitoring -> HealthChip("未开始监听", Panel.Muted, Panel.SoftGray, Panel.Muted)
    health == null -> HealthChip("检查中", Panel.Muted, Panel.SoftGray, Panel.Muted)
    health.level == "error" -> HealthChip("存在异常", Panel.Danger, Panel.SoftDanger, Panel.Danger)
    health.level == "warn" -> HealthChip("需关注", Panel.Warn, Panel.SoftWarn, Panel.Warn)
    health.level == "off" -> HealthChip("检查未启用", Panel.Muted, Panel.SoftGray, Panel.Muted)
    !health.living -> HealthChip("等待开播", Panel.Muted, Panel.SoftGray, Panel.Muted)
    else -> HealthChip("全部正常", Panel.Ok, Panel.SoftOk, Panel.Ok)
}

/**
 * 分区标题上的健康胶囊：读的是"所有房间"的汇总，不是某一张卡片。
 * 多房间时结论后面带上出问题的间数，一眼能看出是"整体还好"还是"有几间要管"。
 */
private fun healthChipOf(rooms: List<RoomState>): HealthChip {
    if (rooms.isEmpty()) return HealthChip("还没有房间", Panel.Muted, Panel.SoftGray, Panel.Muted)
    val mon = rooms.filter { it.monitoring }
    if (mon.isEmpty()) return HealthChip("未开始监听", Panel.Muted, Panel.SoftGray, Panel.Muted)
    val snaps = mon.mapNotNull { it.health }
    if (snaps.isEmpty()) return HealthChip("检查中", Panel.Muted, Panel.SoftGray, Panel.Muted)
    val err = snaps.count { it.level == "error" }
    val warn = snaps.count { it.level == "warn" }
    val off = snaps.count { it.level == "off" }
    // 单房间沿用原来的措辞（和 PC 一致），多房间才补「N 间」
    val multi = mon.size > 1
    return when {
        err > 0 -> HealthChip(
            if (multi) "存在异常 · $err 间" else "存在异常",
            Panel.Danger, Panel.SoftDanger, Panel.Danger
        )
        warn > 0 -> HealthChip(
            if (multi) "需关注 · $warn 间" else "需关注",
            Panel.Warn, Panel.SoftWarn, Panel.Warn
        )
        off == snaps.size -> HealthChip("检查未启用", Panel.Muted, Panel.SoftGray, Panel.Muted)
        mon.all { !it.living } -> HealthChip("等待开播", Panel.Muted, Panel.SoftGray, Panel.Muted)
        else -> HealthChip("全部正常", Panel.Ok, Panel.SoftOk, Panel.Ok)
    }
}

/** 卡片排序权重：越小越靠前。在录的最要紧，其次是排队等名额、等开播录制的 */
private fun roomRank(st: RoomState): Int = when {
    st.recording -> 0
    st.recWait -> 1
    st.recordWanted -> 2
    st.living -> 3
    st.monitoring -> 4
    else -> 5
}

/** 卡片里的健康状态条：一句话结论 + 各项短状态，右侧箭头表示可点 */
@Composable
private fun HealthStrip(
    health: HealthMonitor.Snapshot?,
    monitoring: Boolean,
    onClick: () -> Unit
) {
    val chip = healthChip(health, monitoring)
    // 底色/主色跟着标题上那个入口走（未开播时整条是灰的），各 pill 再按自己那条检查上色
    val fg = chip.fg
    val bg = chip.bg
    val summary = when {
        !monitoring -> "开始监听后每 ${Prefs.HEALTH_TICK_SEC} 秒体检一次"
        health == null -> "首次体检中…"
        else -> health.summary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, Panel.Line, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("●", fontSize = 7.sp, color = fg)
        Spacer(Modifier.width(5.dp))
        Text("健康", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
        Spacer(Modifier.width(6.dp))
        Text(
            summary,
            fontSize = 9.sp,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        // 各项短状态（PC 的 pills）：没启用的不占位置
        health?.checks?.filter { it.level != "off" }?.take(2)?.forEach { check ->
            Spacer(Modifier.width(5.dp))
            Text(
                "${check.name}·${check.short}",
                fontSize = 8.sp,
                color = when (check.level) {
                    "error" -> Panel.Danger
                    "warn" -> Panel.Warn
                    else -> Panel.Ok
                },
                maxLines = 1
            )
        }
        Spacer(Modifier.width(6.dp))
        Text("›", fontSize = 12.sp, color = Panel.Muted)
    }
}

/**
 * 卡片上的风控暂停条：平台连续拦截、这个房间暂时不刷新时显示。
 * 和健康条同一种形制（点不开，只是说明），文案讲清「多久、为什么、不影响什么」——
 * 用户最容易误解的就是「没反应是不是挂了」，其实录制中的流根本没断。
 */
@Composable
private fun RiskStrip(remainSec: Long, reason: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Panel.SoftWarn)
            .border(1.dp, Panel.Line, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("●", fontSize = 7.sp, color = Panel.Warn)
        Spacer(Modifier.width(5.dp))
        Text("风控", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
        Spacer(Modifier.width(6.dp))
        Text(
            buildString {
                append("暂停刷新 ${durationText(remainSec * 1000L)}")
                if (reason.isNotBlank()) append("（$reason）")
                append("，录制中的流不受影响")
            },
            fontSize = 9.sp,
            color = Panel.Warn,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

/**
 * 健康总览弹窗：一个弹窗装下所有房间。
 * 上面是全体结论 + 分档计数 + 最近的体检时间，下面是每个房间一行，
 * 点那一行才展开该房间的检查明细（口径与 PC 端「健康总览 / 房间健康」一致，多房间合成一屏）。
 */
@Composable
private fun HealthOverviewDialog(
    rooms: List<RoomState>,
    initialRid: String,
    onDismiss: () -> Unit
) {
    // 配色跟分区标题上的胶囊一致：一个房间都没监听时是灰的，别用「一切正常」的绿去骗眼睛
    val chip = healthChipOf(rooms)
    val fg = chip.fg
    val bg = chip.bg
    val mon = rooms.filter { it.monitoring }
    val snaps = mon.mapNotNull { it.health }
    val okCount = snaps.count { it.level == "ok" }
    val warnCount = snaps.count { it.level == "warn" }
    val errCount = snaps.count { it.level == "error" }
    // 已经在监听、但还没出第一份快照的，算「体检中」而不是「正常」
    val pendingCount = mon.size - snaps.size
    val idleCount = rooms.size - mon.size
    val livingCount = rooms.count { it.living }
    val recCount = rooms.count { it.recording }
    val checkedAt = snaps.maxOfOrNull { it.checkedAt } ?: 0L
    val headline = when {
        rooms.isEmpty() -> "还没有房间"
        mon.isEmpty() -> "未开始监听"
        snaps.isEmpty() -> "等待首次体检…"
        else -> chip.text
    }
    val sub = buildString {
        append("${rooms.size} 个直播间")
        if (livingCount > 0) append(" · $livingCount 个在播")
        if (recCount > 0) append(" · $recCount 路录制")
        if (mon.isNotEmpty()) append(" · ${mon.size} 个在监听")
    }
    // 打开时把用户点的那一间展开，其余收起；从分区标题进来就全收起，先看汇总
    val expanded = remember {
        mutableStateOf(if (initialRid.isNotBlank()) setOf(initialRid) else emptySet<String>())
    }
    // 自绘弹窗而不是 AlertDialog：M3 的 AlertDialog 会按自己的最小高度留一大块空白，
    // 这里要的是 PC 那个「头部 + 可滚内容 + 底部分隔按钮」的紧凑样子
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = 560.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White)
                .border(1.dp, Panel.Line, RoundedCornerShape(14.dp))
        ) {
            Column {
                // 头部：标题 + 关闭；和 PC 弹窗一样把正文和标题用分隔线分开
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "健康总览",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Panel.Text
                    )
                    Spacer(Modifier.weight(1f))
                    Box(
                        Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("✕", fontSize = 13.sp, color = Panel.Muted)
                    }
                }
                HorizontalDivider(color = Panel.Line)
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 470.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    // 汇总头：图标 + 全体结论 + 房间数/在播/录制路数 + 最近体检时间
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(bg)
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("●", fontSize = 13.sp, color = fg)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(headline, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = fg)
                            Spacer(Modifier.height(2.dp))
                            Text(sub, fontSize = 9.sp, color = Panel.Sub, maxLines = 2)
                        }
                        if (checkedAt > 0L) {
                            Text(
                                "体检 ${refreshTimeText(checkedAt)}",
                                fontSize = 8.sp,
                                color = Panel.Muted
                            )
                        }
                    }

                    // 分档计数：一眼看出几间正常、几间要管；数量为 0 的不占位置
                    if (rooms.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (okCount > 0) Tag("正常 $okCount", Panel.Ok, Panel.SoftOk, 9)
                            if (warnCount > 0) Tag("需关注 $warnCount", Panel.Warn, Panel.SoftWarn, 9)
                            if (errCount > 0) Tag("异常 $errCount", Panel.Danger, Panel.SoftDanger, 9)
                            if (pendingCount > 0) {
                                Tag("体检中 $pendingCount", Panel.Muted, Panel.SoftGray, 9)
                            }
                            if (idleCount > 0) Tag("未监听 $idleCount", Panel.Muted, Panel.SoftGray, 9)
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // 每个房间一行，点一下展开这一间的检查明细（未监听的没有明细，不给箭头）
                    rooms.sortedBy { roomRank(it) }.forEach { st ->
                        val rc = healthChip(st.health, st.monitoring)
                        val h = st.health
                        val open = st.rid in expanded.value
                        val canOpen = st.monitoring && h != null
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.White)
                                .border(1.dp, Panel.Line, RoundedCornerShape(8.dp))
                        ) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = canOpen) {
                                        expanded.value = if (open) expanded.value - st.rid
                                        else expanded.value + st.rid
                                    }
                                    .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("●", fontSize = 8.sp, color = rc.dot)
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    st.nick.ifBlank { RoomId.raw(st.rid) },
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Panel.Text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Spacer(Modifier.width(6.dp))
                                Tag(rc.text, rc.fg, rc.bg, 9)
                                if (canOpen) {
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        if (open) "▾" else "▸",
                                        fontSize = 10.sp,
                                        color = Panel.Muted
                                    )
                                }
                            }
                            // 第二行：房间号 + 直播/录制状态 + 这一间自己的体检时间
                            Text(
                                buildString {
                                    append("${RoomId.platform(st.rid).label} ${RoomId.raw(st.rid)}")
                                    if (st.living) append(" · 直播中")
                                    else if (st.monitoring) append(" · 未开播")
                                    if (st.recording) append(" · 录制中")
                                    if (h != null) append(" · 体检 ${refreshTimeText(h.checkedAt)}")
                                },
                                fontSize = 9.sp,
                                color = Panel.Muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(
                                    start = 24.dp,
                                    end = 10.dp,
                                    bottom = if (open && canOpen) 6.dp else 8.dp
                                )
                            )
                            if (open && h != null) {
                                HorizontalDivider(color = Panel.Line)
                                Column(Modifier.padding(10.dp)) {
                                    h.checks.forEach { check ->
                                        HealthCheckCard(check)
                                        Spacer(Modifier.height(6.dp))
                                    }
                                    if (h.reason.isNotBlank()) {
                                        Text(
                                            h.reason,
                                            fontSize = 9.sp,
                                            color = if (h.level == "error") Panel.Danger else Panel.Warn
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                    }

                    Text(
                        if (mon.isEmpty()) {
                            "监听未开启时不做体检，点「开始监听」后每 ${Prefs.HEALTH_TICK_SEC} 秒检查录制、磁盘与监听刷新。"
                        } else {
                            "后台每 ${Prefs.HEALTH_TICK_SEC} 秒体检一次，异常写进运行日志、警告与严重再发静音通知；点房间名可看明细，判定口径与 PC 端一致。"
                        },
                        fontSize = 9.sp,
                        color = Panel.Muted
                    )
                }
                HorizontalDivider(color = Panel.Line)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text("关闭", color = Panel.Primary) }
                }
            }
        }
    }
}

/** 单条检查（对应 PC 详情弹窗里的 .lml-hd-check）：名称 + 状态徽标 + 键值明细 + 原因 */
@Composable
private fun HealthCheckCard(check: HealthMonitor.Check) {
    val fg = when (check.level) {
        "ok" -> Panel.Ok
        "warn" -> Panel.Warn
        "error" -> Panel.Danger
        else -> Panel.Muted
    }
    val bg = when (check.level) {
        "ok" -> Panel.SoftOk
        "warn" -> Panel.SoftWarn
        "error" -> Panel.SoftDanger
        else -> Panel.SoftGray
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color.White)
            .border(1.dp, Panel.Line, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(check.icon, fontSize = 11.sp, color = fg)
            Spacer(Modifier.width(6.dp))
            Text(
                check.name,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Panel.Text
            )
            Spacer(Modifier.weight(1f))
            Tag(check.short, fg, bg, 9)
        }
        if (check.details.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            check.details.forEach { (k, v) ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(k, fontSize = 9.sp, color = Panel.Muted, modifier = Modifier.width(66.dp))
                    Text(
                        v,
                        fontSize = 9.sp,
                        color = Panel.Sub,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        if (check.reason.isNotBlank()) {
            Spacer(Modifier.height(5.dp))
            Text(check.reason, fontSize = 9.sp, color = fg, maxLines = 3)
        }
    }
}

/** 卡片上「更新于」用的时间：当天只给时分秒，跨天补日期（PC 端是全量日期，手机 chip 放不下） */
private fun refreshTimeText(ts: Long): String {
    if (ts <= 0L) return "—"
    val day = SimpleDateFormat("yyyyMMdd", Locale.CHINA)
    val sameDay = day.format(Date(ts)) == day.format(Date())
    val pattern = if (sameDay) "HH:mm:ss" else "MM-dd HH:mm:ss"
    return SimpleDateFormat(pattern, Locale.CHINA).format(Date(ts))
}

/** 页头：PC 左侧紫色渐变图标 + 「直播监听面板」+ 副标题，右侧状态胶囊 + 设置入口 */
@Composable
private fun PanelHeader(
    statusText: String,
    statusColor: Color,
    statusBg: Color,
    onSettings: () -> Unit
) {
    // 刷新间隔在设置页可改，这里订阅着实时更新
    val pollSec by AppState.pollSec.collectAsState()
    Column(
        Modifier
            .fillMaxWidth()
            // Android 15+ 强制 edge-to-edge：白底铺到状态栏下面，内容自己让出状态栏高度
            .windowInsetsPadding(WindowInsets.statusBars)
            .background(Color.White)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF818CF8), Panel.Primary))),
                contentAlignment = Alignment.Center
            ) {
                Canvas(Modifier.size(16.dp)) {
                    val w = size.width
                    val h = size.height
                    val stroke = 1.6.dp.toPx()
                    drawRoundRect(
                        color = Color.White,
                        topLeft = Offset(0f, h * 0.06f),
                        size = Size(w, h * 0.72f),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(w / 8f),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke)
                    )
                    val p = Path().apply {
                        moveTo(w * 0.4f, h * 0.22f)
                        lineTo(w * 0.66f, h * 0.42f)
                        lineTo(w * 0.4f, h * 0.62f)
                        close()
                    }
                    drawPath(p, Color.White)
                    drawLine(
                        color = Color.White,
                        start = Offset(w * 0.28f, h * 0.94f),
                        end = Offset(w * 0.72f, h * 0.94f),
                        strokeWidth = stroke
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "星曦向荣直播监听面板",
                    fontSize = if (LocalConfiguration.current.screenWidthDp < 420) 13.sp else 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Panel.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    // 窄屏（手机竖持）放不下「· 每 N 秒刷新」，那句在卡片上已经有了
                    if (LocalConfiguration.current.screenWidthDp < 420) {
                        "实时监控抖音 / 哔哩哔哩直播状态与录制信息"
                    } else {
                        "实时监控抖音 / 哔哩哔哩直播状态与录制信息 · 每 $pollSec 秒刷新"
                    },
                    fontSize = 9.sp,
                    color = Panel.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(8.dp))
            Tag("● $statusText", statusColor, statusBg, 10)
            Spacer(Modifier.width(6.dp))
            // 设置入口：存储、电池、开播/下播提醒都在设置页里
            Box(
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.White)
                    .border(1.dp, Panel.Line, RoundedCornerShape(7.dp))
                    .clickable(onClick = onSettings)
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("设置", fontSize = 10.sp, color = Panel.Sub, fontWeight = FontWeight.Medium)
            }
        }
        HorizontalDivider(color = Panel.Line)
    }
}

@Composable
private fun RoomCard(
    nick: String,
    rid: String,
    title: String,
    online: String,
    totalUser: String,
    likes: Long,
    living: Boolean,
    recording: Boolean,
    recordWanted: Boolean,
    monitoring: Boolean,
    quality: String,
    spec: StreamSpec,
    status: String,
    bytes: Long,
    recMs: Long,
    startAt: Long,
    sessionDir: String?,
    coverPath: String?,
    cover: Bitmap?,
    avatar: Bitmap?,
    /** 本房间自己的监听频率（秒） */
    pollSec: Int,
    /** 本房间是否开了开播自动录制 */
    autoRec: Boolean,
    /** 想录但卡在同时录制路数上限上，正在排队等空位 */
    recWait: Boolean = false,
    /** 平台风控暂停：这个房间暂时不刷新 */
    riskPaused: Boolean = false,
    riskRemainSec: Long = 0L,
    riskReason: String = "",
    onStartMonitor: () -> Unit,
    onStopMonitor: () -> Unit,
    onToggleRecord: () -> Unit,
    onOpenDir: () -> Unit,
    onEnterRoom: () -> Unit,
    onPurePlay: () -> Unit,
    aRouteFailed: Boolean,
    onFallback: () -> Unit,
    lastRefreshAt: Long,
    refreshing: Boolean,
    health: HealthMonitor.Snapshot?,
    onOpenHealth: () -> Unit,
    onOpenSettings: () -> Unit,
    onRemoveRoom: () -> Unit,
    onRefresh: () -> Unit
) {
    // 清晰度没拿到时用长破折号占位，别显示光秃秃的 "-"
    val qText = if (quality.isBlank() || quality.trim() == "-") "—" else Quality.zh(quality)
    // 没开播的房间走紧凑卡片：封面占位、指标（全是「—」）、录制条、健康条统统不占位置，
    // 一屏能多看两三间；主播一开播自动长回完整卡片，不用手动切
    val compact = !living
    PanelCard(Modifier.fillMaxWidth()) {
        Column {
            // PC 的直播中卡片顶部有 3px 绿色顶条
            if (living) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Panel.Ok)
                )
            }

            // 头部：头像 + 昵称 + 平台标签/房间ID/刷新频率 + 右侧状态胶囊
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (living) {
                            Brush.verticalGradient(listOf(Color(0xFFF1FBF4), Color(0xFFFCFEFD)))
                        } else {
                            Brush.verticalGradient(listOf(Color.White, Color.White))
                        }
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                // 头像与昵称块整体垂直居中；状态胶囊和刷新按钮在右侧同行居中
                verticalAlignment = Alignment.CenterVertically
            ) {
                val avatarBmp = remember(avatar) { avatar?.asImageBitmap() }
                Box(
                    modifier = Modifier
                        // 紧凑卡头像小一号，别为一张没开播的卡片把整行撑高
                        .size(if (compact) 32.dp else 38.dp)
                        .clip(CircleShape)
                        .background(if (living) Color(0xFFE3F5E8) else Panel.SoftGray),
                    contentAlignment = Alignment.Center
                ) {
                    if (avatarBmp != null) {
                        Image(
                            bitmap = avatarBmp,
                            contentDescription = "主播头像",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                        )
                    } else {
                        Text(
                            nick.take(1),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Panel.Primary
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    // 状态胶囊跟昵称同一行（和 PC 卡片一致）：手机窄屏上右侧只留三个小按钮，
                    // 房间号才有地方完整显示，不会被胶囊挤成「5419762…」
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            nick,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Panel.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(6.dp))
                        when {
                            recording -> Tag("● 录制中", Panel.Danger, Panel.SoftDanger, 9)
                            riskPaused -> Tag("● 风控暂停", Panel.Warn, Panel.SoftWarn, 9)
                            recordWanted -> Tag("● 待录制", Panel.Warn, Panel.SoftWarn, 9)
                            living -> Tag("● 直播中", Panel.Ok, Panel.SoftOk, 9)
                            monitoring -> Tag("● 监听中", Panel.Primary, Panel.SoftPrimary, 9)
                            else -> Tag("● 未监听", Panel.Muted, Panel.SoftGray, 9)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val plat = RoomId.platform(rid)
                        // 抖音用面板主色，哔哩哔哩用它自己的品牌粉，扫一眼就知道这间是哪个站
                        if (plat == LivePlatform.BILIBILI) {
                            Tag(plat.label, Color(0xFFFB7299), Color(0xFFFEF0F5), 9)
                        } else {
                            Tag(plat.label, Panel.Sub, Panel.SoftGray, 9)
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "房间 ${RoomId.raw(rid).ifBlank { "—" }}",
                            fontSize = 10.sp,
                            color = Panel.Sub,
                            maxLines = 1,
                            // 没有 weight 时在窄屏上会被旁边的胶囊挤没，房间号是硬信息，必须让出来
                            modifier = Modifier.weight(1f, fill = false),
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    // 没开播又没在监听时，「频率」这会儿还轮不到它起作用，整行省掉（设置里能看）；
                    // 风控暂停时这行必须留着——紧凑卡上这是唯一能说清「为什么不动了」的地方
                    if (!compact || monitoring || riskPaused) {
                        Spacer(Modifier.height(3.dp))
                        if (riskPaused) {
                            Text(
                                buildString {
                                    append("● 风控暂停 剩 ${durationText(riskRemainSec * 1000L)}")
                                    if (riskReason.isNotBlank()) append(" · $riskReason")
                                    append("，暂停期内不请求接口")
                                },
                                fontSize = 9.sp,
                                color = Panel.Warn,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            // 与 PC 端卡片头一致：刷新过才写「更新于 时间」，还没刷过就只留频率，不摆一个空破折号
                            Text(
                                buildString {
                                    if (lastRefreshAt > 0L) append("更新于 ${refreshTimeText(lastRefreshAt)} · ")
                                    append("频率 ${pollSec}s")
                                    if (autoRec) append(" · 开播自动录")
                                },
                                fontSize = 9.sp,
                                color = Panel.Muted,
                                maxLines = 1
                            )
                        }
                    }
                }
                Spacer(Modifier.width(6.dp))
                Row(
                    modifier = Modifier.align(Alignment.CenterVertically),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 状态胶囊已经上移到昵称行，这里只放刷新 / 设置 / 移除三个小按钮
                    // 手动刷新：和 PC 端 badge 里那个小刷新按钮一个位置、一个手感
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (refreshing) Panel.SoftGray else Color.White)
                            .border(1.dp, Panel.Line, RoundedCornerShape(7.dp))
                            .clickable(enabled = !refreshing, onClick = onRefresh),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "↻",
                            fontSize = 14.sp,
                            color = if (refreshing) Panel.Muted else Panel.Sub,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    // 房间设置：监听频率 / 循环监听 / 开播自动录制（每个房间一份）
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(Color.White)
                            .border(1.dp, Panel.Line, RoundedCornerShape(7.dp))
                            .clickable(onClick = onOpenSettings),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("⚙", fontSize = 13.sp, color = Panel.Sub)
                    }
                    // 移除房间：未监听时才给，监听中的房间要先停再移除
                    if (!monitoring) {
                        Spacer(Modifier.width(4.dp))
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(Color.White)
                                .border(1.dp, Panel.Line, RoundedCornerShape(7.dp))
                                .clickable(onClick = onRemoveRoom),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("✕", fontSize = 12.sp, color = Panel.Muted)
                        }
                    }
                }
            }

            HorizontalDivider(color = Panel.Line)

            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                // 封面：优先内存里的，其次归档目录里存的 jpg
                val bmp = remember(cover, coverPath) {
                    cover?.asImageBitmap() ?: coverPath?.let { path ->
                        runCatching { BitmapFactory.decodeFile(path) }.getOrNull()?.asImageBitmap()
                    }
                }
                // 封面：按 PC 端「单列卡片」样式（.lml-main 竖排时的 .lml-cover）——
                // 通栏一个人占一行，完整展示不裁剪（contain），高度随图自适应
                // 高度上限按 PC 的 26rem 与卡片宽度比例（约 0.4）折算，竖图/方图不会占掉半屏
                // 没开播的卡片不占这块：那一整块只是一句「未开启监听」的占位，不值 130~240dp
                if (!compact) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF14161C))
                            .heightIn(min = 128.dp, max = 240.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (bmp != null) {
                            Image(
                                bitmap = bmp,
                                contentDescription = "直播间封面",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            // 文案跟着状态走：没点监听就说「未开启监听」，别把「没在监听」说成「主播没开播」
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    when {
                                        living -> "正在直播"
                                        monitoring -> "当前未开播"
                                        else -> "未开启监听"
                                    },
                                    fontSize = 11.sp,
                                    color = Color(0xFFB9BFCC)
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    when {
                                        living -> "正在获取直播间封面"
                                        monitoring -> "等待主播开播，封面自动刷新"
                                        else -> "点「开始监听」后自动获取封面"
                                    },
                                    fontSize = 9.sp,
                                    color = Color(0xFF7E8598)
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                }

                // 未开播时只在有标题（上一场留下的缓存）时才占这一行，没有就整行省掉
                if (!compact || title.isNotBlank()) {
                    Text(
                        title.ifBlank {
                            when {
                                living -> "直播中"
                                monitoring -> "当前未开播"
                                else -> "未开启监听"
                            }
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Panel.Text,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(Modifier.height(8.dp))
                }

                // 指标 / 录制状态条 / 健康条只长在开播的卡片上：没开播时这几块全是「—」「● 未录制」
                // 和一句「点开始监听后体检」，除了占高度没有任何信息
                if (!compact) {
                // 指标：PC 的「开始时间 / 当前在线 / 总观看 / 点赞数」+ 本机录制相关的清晰度、监控状态
                Row {
                    Metric("开始时间", if (startAt > 0) timeText(startAt) else "—", Modifier.weight(1f))
                    Metric("当前在线", fmtCount(online), Modifier.weight(1f))
                }
                Spacer(Modifier.height(6.dp))
                Row {
                    Metric("总观看", if (totalUser.isBlank()) "—" else fmtCount(totalUser), Modifier.weight(1f))
                    Metric("点赞数", if (likes > 0) fmtCount(likes) else "—", Modifier.weight(1f))
                }
                Spacer(Modifier.height(6.dp))
                Row {
                    Metric("清晰度", qText, Modifier.weight(1f))
                    Metric(
                        "监控状态",
                        when {
                            recording -> "录制中"
                            recordWanted -> "等待开播"
                            monitoring -> "运行中"
                            else -> "已停止"
                        },
                        Modifier.weight(1f)
                    )
                }

                Spacer(Modifier.height(10.dp))

                // 录制状态条（对应 PC「录制状态：蓝光 ｜ ● 正在录制 ｜ 已录制 … / 保存路径」）
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFF8F9FB))
                        .border(1.dp, Panel.Line, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("录制状态", fontSize = 9.sp, color = Panel.Muted)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            qText,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium,
                            color = Panel.Text
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            when {
                                recording -> "● 正在录制"
                                recordWanted -> "● 等待开播录制"
                                recWait -> "● 排队等录制"
                                monitoring -> "● 仅监听"
                                else -> "● 未录制"
                            },
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium,
                            color = when {
                                recording -> Panel.Danger
                                recordWanted -> Panel.Warn
                                recWait -> Panel.Warn
                                monitoring -> Panel.Primary
                                else -> Panel.Muted
                            }
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            recording -> buildString {
                                append("已录制 ${durationText(recMs)}")
                                append(" ｜ ${"%.1f".format(bytes / 1024.0 / 1024.0)} MB")
                                if (spec.fps > 0) append(" ｜ ${spec.fps}fps")
                                if (spec.kbps > 0) append(" ｜ ${spec.kbps} kbps")
                            }
                            // 被同时录制路数挡住时，把「为什么没录、什么时候会录」写在卡片上
                            recWait -> "已有 ${Prefs.maxRec} 路在录，本房间排队中 · 空出名额自动开始"
                            spec.isEmpty -> status
                            else -> "流规格：${spec.text()}"
                        },
                        fontSize = 10.sp,
                        color = Panel.Sub
                    )
                    if (sessionDir != null) {
                        Spacer(Modifier.height(3.dp))
                        Text(
                            "保存路径：$sessionDir",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // 风控暂停条（只在完整卡上加，紧凑卡那行已经写了）：说清「暂停多久、为什么、影响谁」
                if (riskPaused) {
                    Spacer(Modifier.height(8.dp))
                    RiskStrip(riskRemainSec, riskReason)
                }

                Spacer(Modifier.height(8.dp))

                // 健康状态条（对应 PC 卡片的 .lml-health）：一句话结论 + 各项短状态，点开总览
                HealthStrip(health, monitoring, onOpenHealth)
                }
            }

            HorizontalDivider(color = Panel.Line)

            // 按钮区：监听、录制两个键互斥展示；纯享播放 / 打开目录走次按钮
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(10.dp)
            ) {
                // 没开播又没在等开播时，「进入直播间 / 打开录像目录」并进同一行，省掉一整行
                val recButton = living || recordWanted
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (monitoring) {
                        GhostButton(
                            "停止监听",
                            Modifier.weight(1f),
                            fg = Panel.Danger
                        ) { onStopMonitor() }
                    } else {
                        PrimaryButton("开始监听", Modifier.weight(1f)) { onStartMonitor() }
                    }
                    when {
                        recordWanted -> DangerButton("停止录制", Modifier.weight(1f)) { onToggleRecord() }
                        living -> PrimaryButton("开始录制", Modifier.weight(1f)) { onToggleRecord() }
                        else -> {
                            GhostButton("进入直播间", Modifier.weight(1f), fg = Panel.Primary) { onEnterRoom() }
                            GhostButton("打开录像目录", Modifier.weight(1f)) { onOpenDir() }
                        }
                    }
                }

                if (recButton) {
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (living) GhostButton("纯享播放", Modifier.weight(1f)) { onPurePlay() }
                        GhostButton("进入直播间", Modifier.weight(1f), fg = Panel.Primary) { onEnterRoom() }
                        GhostButton("打开录像目录", Modifier.weight(1f)) { onOpenDir() }
                    }
                }

                // 只有 A 路（纯 HTTP 接口）取流失败时才在卡片上露出兜底入口。
                // 哔哩哔哩不需要这套：它的接口本来就不签名，取不到地址是房间/网络问题，网页也捞不出更好用的流
                if (aRouteFailed && RoomId.platform(rid) == LivePlatform.DOUYIN) {
                    Spacer(Modifier.height(6.dp))
                    GhostButton(
                        "兜底取流（A 路取不到地址，手动抓一次）",
                        Modifier.fillMaxWidth(),
                        fg = Panel.Warn
                    ) { onFallback() }
                }
            }
        }
    }
}

private fun timeText(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(ms))

/** 人数格式与 PC 端 formatNumber 一致：≥100万→x.x百万，≥1万→x.x万，≥1000→千分位，其余原数 */
private fun fmtCount(n: Long): String = when {
    n >= 1_000_000 -> "%.1f百万".format(n / 1_000_000.0)
    n >= 10_000 -> "%.1f万".format(n / 10_000.0)
    n >= 1_000 -> "%,d".format(n)
    else -> n.toString()
}

/** 接口给的展示值（「263」「32.3万」）：带单位的原样保留，纯数字才走同一套格式化 */
private fun fmtCount(s: String): String {
    val t = s.trim()
    if (t.isEmpty() || t == "-") return "—"
    if (t.contains("万")) return t
    val n = t.replace(",", "").toLongOrNull() ?: return t
    return fmtCount(n)
}

private fun durationText(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = total % 3600 / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
