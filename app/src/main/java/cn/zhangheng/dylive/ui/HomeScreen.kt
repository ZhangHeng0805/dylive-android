package cn.zhangheng.dylive.ui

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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import cn.zhangheng.dylive.ArchiveActivity
import cn.zhangheng.dylive.PlayActivity
import cn.zhangheng.dylive.SettingsActivity
import cn.zhangheng.dylive.WebFallbackActivity
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.core.Quality
import cn.zhangheng.dylive.core.RoomCache
import cn.zhangheng.dylive.core.RoomInput
import cn.zhangheng.dylive.core.RoomLauncher
import cn.zhangheng.dylive.core.RoomProbe
import cn.zhangheng.dylive.core.StreamSpec
import cn.zhangheng.dylive.health.HealthMonitor
import cn.zhangheng.dylive.service.MonitorService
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
    var parsing by remember { mutableStateOf(false) }
    // 解析失败（短链失效、作品链接、网络不通）具体原因，直接显示在对话框里
    var parseError by remember { mutableStateOf("") }
    // 运行日志默认折叠，点标题展开；状态放这儿，滚出屏幕也不丢
    var logsOpen by remember { mutableStateOf(false) }
    // 解析成功但当前正在监听/录制：先挂起，等二次确认后再真正换房间
    var pendingRid by remember { mutableStateOf("") }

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
    var refreshing by remember { mutableStateOf(false) }
    // 健康检查：后台每 15 秒体检一次的结果，卡片健康条 / 标题入口 / 总览弹窗共用
    // 现在每个房间一份（多房间后各自独立），界面读的是当前聚焦房间那份
    val health = AppState.focusRoom.collectAsState().value?.health
    var showHealth by remember { mutableStateOf(false) }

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
        // 上次识别过的主播名/头像先铺上，别让卡片空着
        RoomCache.restoreIntoRoom(Prefs.webRid)
    }

    // 打开「新增监听」对话框时重读一次最近记录，保证看到的是最新的昵称
    LaunchedEffect(showAdd) {
        AppState.syncRecents()
    }

    val statusText = when {
        recording -> "录制中"
        living -> "直播中"
        monitoring -> "监听中"
        else -> "已停止"
    }
    val statusColor = when {
        recording -> Panel.Danger
        living -> Panel.Ok
        monitoring -> Panel.Primary
        else -> Panel.Muted
    }
    val statusBg = when {
        recording -> Panel.SoftDanger
        living -> Panel.SoftOk
        monitoring -> Panel.SoftPrimary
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
                            // 已有房间号就预填，方便改成别的直播间
                            draftInput = rid
                            parseError = ""
                            showAdd = true
                        }
                    }
                }
            }

            // ---------------- 分组标题 ----------------
            item {
                Row(
                    modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (living) Panel.Ok else Panel.Muted)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (living) "直播房间" else "离线房间",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Panel.Text
                    )
                    Spacer(Modifier.width(8.dp))
                    // 分区标题右侧就是健康入口（对应 PC 的 .lml-health-chip），点开健康总览
                    val chip = healthChip(health, monitoring)
                    Tag(
                        chip.text,
                        chip.fg,
                        chip.bg,
                        9,
                        modifier = Modifier.clickable { showHealth = true },
                        dot = chip.dot
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        "${if (rid.isBlank()) 0 else 1} 个房间",
                        fontSize = 10.sp,
                        color = Panel.Muted
                    )
                }
            }

            // ---------------- 房间卡片 ----------------
            item {
                RoomCard(
                    nick = nick.ifBlank { if (rid.isBlank()) "未添加直播间" else "等待识别主播" },
                    rid = curRid.ifBlank { rid },
                    title = title,
                    online = online,
                    totalUser = totalUser,
                    likes = likes,
                    living = living,
                    recording = recording,
                    recordWanted = recordWanted,
                    monitoring = monitoring,
                    quality = quality,
                    spec = spec,
                    status = status,
                    bytes = bytes,
                    recMs = recMs,
                    startAt = startAt,
                    sessionDir = sessionDir,
                    coverPath = coverPath,
                    cover = cover,
                    avatar = avatar,
                    onStartMonitor = {
                        if (rid.isBlank()) {
                            draftInput = ""
                            parseError = ""
                            showAdd = true
                        } else {
                            Prefs.webRid = rid
                            MonitorService.start(ctx)
                        }
                    },
                    onStopMonitor = { MonitorService.stop(ctx) },
                    onToggleRecord = {
                        if (rid.isBlank()) {
                            draftInput = ""
                            parseError = ""
                            showAdd = true
                        } else {
                            Prefs.webRid = rid
                            if (recordWanted) MonitorService.stopRecord(ctx)
                            else MonitorService.startRecord(ctx)
                        }
                    },
                    onOpenDir = {
                        ctx.startActivity(Intent(ctx, ArchiveActivity::class.java))
                    },
                    onEnterRoom = {
                        RoomLauncher.openLive(ctx, curRid.ifBlank { rid })
                    },
                    onPurePlay = {
                        ctx.startActivity(PlayActivity.intent(ctx, curRid.ifBlank { rid }))
                    },
                    aRouteFailed = aRouteFailed,
                    onFallback = {
                        // 带着这张卡片的房间号进去：兜底抓到的流只落到这个房间上
                        ctx.startActivity(WebFallbackActivity.intent(ctx, curRid.ifBlank { rid }))
                    },
                    lastRefreshAt = lastRefreshAt,
                    refreshing = refreshing,
                    health = health,
                    onOpenHealth = { showHealth = true },
                    onRefresh = refresh@{
                        if (refreshing) return@refresh
                        val target = curRid.ifBlank { rid }
                        if (target.isBlank()) {
                            draftInput = ""
                            parseError = ""
                            showAdd = true
                            return@refresh
                        }
                        refreshing = true
                        scope.launch {
                            if (monitoring) {
                                // 监听中：让这个房间的会话跳过本轮等待，立刻重跑（和 PC 端「刷新该房间」一个意思）
                                val before = AppState.lastRefreshAt.value
                                MonitorService.refresh(ctx, target)
                                withTimeoutOrNull(8_000L) {
                                    AppState.lastRefreshAt.first { it > before }
                                }
                            } else {
                                // 没开监听：只拉一次昵称/头像/封面，不动「是否在播」这类本场状态
                                val ok = RoomProbe.once(target)
                                if (!ok) Toast.makeText(ctx, "刷新失败，检查网络后重试", Toast.LENGTH_SHORT).show()
                            }
                            refreshing = false
                        }
                    }
                )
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

    // 真正落地房间切换：写 prefs、记日志、拉起监听（服务里检测到房间号变了会先给当前这场收尾）
    fun switchRoom(id: String, prev: String) {
        val from = AppState.nickName.value.ifBlank { prev }
        rid = id
        Prefs.webRid = id
        Prefs.pushRecent(id, Prefs.cachedNick(id))
        when {
            prev.isBlank() -> AppState.log("新增监听：$id")
            prev == id -> AppState.log("监听直播间未变：$id")
            else -> AppState.log("切换直播间：$from → $id")
        }
        if (prev == id && prev.isNotBlank()) {
            Toast.makeText(ctx, "已经是这个直播间，已重新开始监听", Toast.LENGTH_SHORT).show()
        }
        // 带上房间号：多房间后服务不再靠"界面上正在看的房间"猜目标
        MonitorService.start(ctx, id)
    }

    if (showAdd) {
        // 最近监听来自 AppState.recents：服务补到昵称、点「清空」都会实时刷新列表
        // 本版只监听一个直播间：已有房间时「新增」其实是替换，必须在对话框里讲清楚
        val hasRoom = Prefs.webRid.isNotBlank() || rid.isNotBlank()
        val curLabel = nick.ifBlank { Prefs.webRid }.ifBlank { rid }.ifBlank { "当前直播间" }
        val warnText = when {
            !hasRoom -> ""
            recording -> "正在录制「$curLabel」。本版一次只监听一个直播间，替换会先停止当前录制，再切到新直播间。"
            monitoring -> "正在监听「$curLabel」。本版一次只监听一个直播间，替换后当前场次信息会清空，不会同时监听两个。"
            else -> "已有直播间「$curLabel」。本版一次只监听一个直播间，替换后不会同时保留两个。"
        }
        val confirmText = when {
            !hasRoom -> "开始监听"
            recording -> "停止录制并切换"
            else -> "替换并开始监听"
        }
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
                    Text(
                        "填直播间号，或者直接粘贴直播间链接、v.douyin.com 分享短链、App 分享口令（一整段带链接的文字），会自动认出房间号。",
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
                        label = { Text("直播间号 / 链接 / 分享口令") },
                        placeholder = { Text("232551178364") },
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
                                val isCur = r.rid == Prefs.webRid
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            draftInput = r.rid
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
                                    if (isCur) {
                                        Spacer(Modifier.width(6.dp))
                                        Text("当前", fontSize = 9.sp, color = Panel.Ok)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(r.rid, fontSize = 10.sp, color = Panel.Muted)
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
                            parseError = "请先填直播间号，或者粘贴直播间链接、分享口令"
                            parsing = false
                            return@TextButton
                        }
                        scope.launch {
                            parsing = true
                            parseError = ""
                            // try/finally 保证解析异常也不会把按钮永久留在「解析中…」
                            val r = try {
                                RoomInput.parseDetailed(input)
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
                                    draftInput = ""
                                    parseError = ""
                                    showAdd = false
                                    // 监听中/录制中直接换房间会打断当前任务，先弹二次确认
                                    if (prev.isNotBlank() && prev != id && (monitoring || recording)) {
                                        pendingRid = id
                                    } else {
                                        switchRoom(id, prev)
                                    }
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

    // 替换二次确认：只有当前正在监听/录制时才会走到这里
    if (pendingRid.isNotBlank()) {
        val fromLabel = nick.ifBlank { Prefs.webRid }.ifBlank { "当前直播间" }
        AlertDialog(
            onDismissRequest = { pendingRid = "" },
            title = { Text(if (recording) "确认停止录制并替换？" else "确认替换直播间？") },
            text = {
                Column {
                    Text(
                        if (recording) {
                            "正在录制「$fromLabel」。替换会先收尾保存当前录像并停止录制，再切到新直播间；已写入的视频保留。"
                        } else {
                            "正在监听「$fromLabel」。替换会停止当前监听并清空本场信息（开播时间、在线人数、清晰度等），再切到新直播间。"
                        },
                        fontSize = 12.sp,
                        color = Panel.Text
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("新直播间：$pendingRid", fontSize = 11.sp, color = Panel.Primary)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = pendingRid
                    pendingRid = ""
                    switchRoom(target, Prefs.webRid)
                }) {
                    Text(
                        if (recording) "停止录制并切换" else "确认替换",
                        color = if (recording) Panel.Danger else Panel.Primary
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRid = "" }) { Text("取消，保持当前直播间") }
            }
        )
    }

    // 健康总览：卡片健康条和标题上的健康入口都开这一个弹窗
    if (showHealth) {
        HealthOverviewDialog(
            health = health,
            monitoring = monitoring,
            roomName = nick.ifBlank { Prefs.webRid }.ifBlank { "当前直播间" },
            onDismiss = { showHealth = false }
        )
    }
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

/** 健康总览弹窗：汇总 + 每条检查的明细，口径与 PC 端「健康总览 / 房间健康」一致（本版单房间合一屏） */
@Composable
private fun HealthOverviewDialog(
    health: HealthMonitor.Snapshot?,
    monitoring: Boolean,
    roomName: String,
    onDismiss: () -> Unit
) {
    // 配色跟标题上的健康入口一致：未开播/未监听时是灰的，别用「一切正常」的绿去骗眼睛
    val chip = healthChip(health, monitoring)
    val fg = chip.fg
    val bg = chip.bg
    val headline = when {
        !monitoring -> "未开始监听"
        health == null -> "等待首次体检…"
        else -> health.summary
    }
    val sub = buildString {
        append(roomName)
        if (health != null) {
            append(" · ")
            append(if (health.living) "直播中" else "未直播")
            append(" · ")
            append(if (health.recording) "录制中" else "未录制")
        }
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
                    // 汇总头：图标 + 结论 + 房间状态 + 最近体检时间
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
                        if (health != null) {
                            Text(
                                "体检 ${refreshTimeText(health.checkedAt)}",
                                fontSize = 8.sp,
                                color = Panel.Muted
                            )
                        }
                    }

                    if (health != null) {
                        Spacer(Modifier.height(8.dp))
                        health.checks.forEach { check ->
                            HealthCheckCard(check)
                            Spacer(Modifier.height(6.dp))
                        }
                        if (health.reason.isNotBlank()) {
                            Text(
                                health.reason,
                                fontSize = 9.sp,
                                color = if (health.level == "error") Panel.Danger else Panel.Warn
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                    }

                    Text(
                        if (monitoring) {
                            "后台每 ${Prefs.HEALTH_TICK_SEC} 秒体检一次，异常写进运行日志、警告与严重再发静音通知；判定口径与 PC 端一致。"
                        } else {
                            "监听未开启时不做体检，点「开始监听」后每 ${Prefs.HEALTH_TICK_SEC} 秒检查录制、磁盘与监听刷新。"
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
                        "实时监控抖音直播状态与录制信息"
                    } else {
                        "实时监控抖音直播状态与录制信息 · 每 $pollSec 秒刷新"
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
    onRefresh: () -> Unit
) {
    // 清晰度没拿到时用长破折号占位，别显示光秃秃的 "-"
    val qText = if (quality.isBlank() || quality.trim() == "-") "—" else Quality.zh(quality)
    // 刷新间隔在设置页可改，卡片上的「刷新 120s」跟着变
    val pollSec by AppState.pollSec.collectAsState()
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
                        .size(38.dp)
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
                    Text(
                        nick,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Panel.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Tag("抖音", Panel.Sub, Panel.SoftGray, 9)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "房间 ${rid.ifBlank { "-" }}",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            maxLines = 1
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    // 与 PC 端卡片头一致：刷新过才写「更新于 时间」，还没刷过就只留频率，不摆一个空破折号
                    Text(
                        if (lastRefreshAt > 0L) {
                            "更新于 ${refreshTimeText(lastRefreshAt)} · 频率 ${pollSec}s"
                        } else {
                            "频率 ${pollSec}s"
                        },
                        fontSize = 9.sp,
                        color = Panel.Muted,
                        maxLines = 1
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(
                    modifier = Modifier.align(Alignment.CenterVertically),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    when {
                        recording -> Tag("● 录制中", Panel.Danger, Panel.SoftDanger, 9)
                        recordWanted -> Tag("● 待录制", Panel.Warn, Panel.SoftWarn, 9)
                        living -> Tag("● 直播中", Panel.Ok, Panel.SoftOk, 9)
                        monitoring -> Tag("● 监听中", Panel.Primary, Panel.SoftPrimary, 9)
                        else -> Tag("● 未监听", Panel.Muted, Panel.SoftGray, 9)
                    }
                    Spacer(Modifier.width(6.dp))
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
                                monitoring -> "● 仅监听"
                                else -> "● 未录制"
                            },
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium,
                            color = when {
                                recording -> Panel.Danger
                                recordWanted -> Panel.Warn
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

                Spacer(Modifier.height(8.dp))

                // 健康状态条（对应 PC 卡片的 .lml-health）：一句话结论 + 各项短状态，点开总览
                HealthStrip(health, monitoring, onOpenHealth)
            }

            HorizontalDivider(color = Panel.Line)

            // 按钮区：监听、录制两个键互斥展示；纯享播放 / 打开目录走次按钮
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(10.dp)
            ) {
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
                    if (recordWanted) {
                        DangerButton("停止录制", Modifier.weight(1f)) { onToggleRecord() }
                    } else if (living) {
                        PrimaryButton("开始录制", Modifier.weight(1f)) { onToggleRecord() }
                    }
                }

                if (living) {
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GhostButton("纯享播放", Modifier.weight(1f)) { onPurePlay() }
                        GhostButton("进入直播间", Modifier.weight(1f), fg = Panel.Primary) { onEnterRoom() }
                        GhostButton("打开录像目录", Modifier.weight(1f)) { onOpenDir() }
                    }
                } else {
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GhostButton("进入直播间", Modifier.weight(1f), fg = Panel.Primary) { onEnterRoom() }
                        GhostButton("打开录像目录", Modifier.weight(1f)) { onOpenDir() }
                    }
                }

                // 只有 A 路（纯 HTTP 接口）取流失败时才在卡片上露出兜底入口
                if (aRouteFailed) {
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
