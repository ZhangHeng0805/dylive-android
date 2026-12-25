package cn.zhangheng.dylive.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.zhangheng.dylive.ArchiveActivity
import cn.zhangheng.dylive.PlayActivity
import cn.zhangheng.dylive.WebFallbackActivity
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Archive
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.core.Quality
import cn.zhangheng.dylive.core.RoomCache
import cn.zhangheng.dylive.core.StreamSpec
import cn.zhangheng.dylive.service.MonitorService
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 首页按 PC 端「直播监听面板」的排版走：
 * 标题栏 → 三张统计卡 → 操作条 → 房间卡片（封面 / 标题 / 指标 / 录制状态 / 保存路径 / 操作）→ 运行日志。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val ctx = LocalContext.current
    var rid by remember { mutableStateOf(Prefs.webRid) }
    var showAdd by remember { mutableStateOf(false) }
    var draftRid by remember { mutableStateOf("") }

    val status by AppState.status.collectAsState()
    val living by AppState.living.collectAsState()
    val recording by AppState.recording.collectAsState()
    val recordWanted by AppState.recordWanted.collectAsState()
    val aRouteFailed by AppState.aRouteFailed.collectAsState()
    val monitoring by AppState.monitoring.collectAsState()
    val bytes by AppState.bytes.collectAsState()
    val quality by AppState.quality.collectAsState()
    val spec by AppState.spec.collectAsState()
    val logs by AppState.logs.collectAsState()
    val sessionDir by AppState.sessionDir.collectAsState()
    val nick by AppState.nickName.collectAsState()
    val title by AppState.title.collectAsState()
    val online by AppState.online.collectAsState()
    val startAt by AppState.startAt.collectAsState()
    val coverPath by AppState.coverPath.collectAsState()
    val cover by AppState.cover.collectAsState()
    val avatar by AppState.avatar.collectAsState()
    val curRid by AppState.webRid.collectAsState()

    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }

    // 每秒顺带检查一次"所有文件访问"有没有被授权，去设置里开完回来界面立刻变
    val allFiles = remember(now) { Archive.hasAllFiles() }

    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        // 上次识别过的主播名/头像先铺上，别让卡片空着
        RoomCache.restoreIntoState(Prefs.webRid)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("星曦向荣直播监听", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(
                            "抖音直播间 · 纯安卓监听与录制",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                },
                actions = {
                    Pill(
                        text = when {
                            recording -> "录制中"
                            living -> "直播中"
                            monitoring -> "监听中"
                            else -> "已停止"
                        },
                        bg = if (recording) Color(0xFFE8F7EC) else Color(0xFFF1F3F5),
                        fg = if (recording) Color(0xFF1F9254) else Color(0xFF6B7280)
                    )
                    Spacer(Modifier.width(12.dp))
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .background(Color(0xFFF6F7F9))
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item { Spacer(Modifier.height(2.dp)) }

            // ---------------- 统计卡 ----------------
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatCard("监控房间", if (rid.isBlank()) "0" else "1", Modifier.weight(1f))
                    StatCard("正在直播", if (living) "1" else "0", Modifier.weight(1f))
                    StatCard("正在录制", if (recording) "1" else "0", Modifier.weight(1f))
                }
            }

            // ---------------- 操作条 ----------------
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                draftRid = rid
                                showAdd = true
                            }
                        ) { Text("＋ 新增直播监听", fontSize = 13.sp) }
                        OutlinedButton(onClick = { openStorageSettings(ctx) }) {
                            Text(
                                if (allFiles) "存储：公共目录" else "存储权限",
                                fontSize = 13.sp,
                                color = if (allFiles) Color(0xFF6B7280) else Color(0xFFE0245E)
                            )
                        }
                        OutlinedButton(onClick = { openBatterySettings(ctx) }) {
                            Text("电池优化", fontSize = 13.sp)
                        }
                    }
                }
            }

            // ---------------- 房间卡片 ----------------
            item {
                RoomCard(
                    nick = nick.ifBlank { if (rid.isBlank()) "未添加直播间" else "等待识别主播" },
                    rid = curRid.ifBlank { rid },
                    title = title,
                    online = online,
                    living = living,
                    recording = recording,
                    recordWanted = recordWanted,
                    monitoring = monitoring,
                    quality = quality,
                    spec = spec,
                    status = status,
                    bytes = bytes,
                    startAt = startAt,
                    now = now,
                    sessionDir = sessionDir,
                    coverPath = coverPath,
                    cover = cover,
                    avatar = avatar,
                    onStartMonitor = {
                        if (rid.isBlank()) {
                            draftRid = ""
                            showAdd = true
                        } else {
                            Prefs.webRid = rid
                            MonitorService.start(ctx)
                        }
                    },
                    onStopMonitor = { MonitorService.stop(ctx) },                    onToggleRecord = {
                        if (rid.isBlank()) {
                            draftRid = ""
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
                    onPurePlay = {
                        ctx.startActivity(PlayActivity.intent(ctx, curRid.ifBlank { rid }))
                    },
                    aRouteFailed = aRouteFailed,
                    onFallback = {
                        ctx.startActivity(Intent(ctx, WebFallbackActivity::class.java))
                    }
                )
            }

            // ---------------- 运行日志 ----------------
            item {
                Text(
                    "运行日志",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(start = 2.dp, top = 4.dp)
                )
            }
            if (logs.isEmpty()) {
                item {
                    Text(
                        "暂无日志",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(start = 2.dp)
                    )
                }
            }
            items(logs) { line ->
                Text(
                    text = line,
                    fontSize = 11.sp,
                    color = Color(0xFF4B5563)
                )
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("新增直播监听") },
            text = {
                Column {
                    Text(
                        "填抖音直播间号：浏览器打开 live.douyin.com/123456789，斜杠后面那串数字就是。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.outline
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = draftRid,
                        onValueChange = { input ->
                            draftRid = input.filter { it.isDigit() }.take(30)
                        },
                        label = { Text("抖音直播间号") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        rid = draftRid.trim()
                        Prefs.webRid = rid
                        showAdd = false
                        if (rid.isNotBlank()) MonitorService.start(ctx)
                    },
                    enabled = draftRid.isNotBlank()
                ) { Text("开始监听") }
            },
            dismissButton = {
                TextButton(onClick = { showAdd = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun Pill(text: String, bg: Color, fg: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text, fontSize = 11.sp, color = fg, fontWeight = FontWeight.Medium)
    }
}

/** 与 PC 网页端一致的卡片外观：白底 + 1dp 浅灰描边 + 12dp 圆角 */
private val CardBorder = BorderStroke(1.dp, Color(0xFFE4E7EC))
private val CardShape = RoundedCornerShape(12.dp)

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = CardBorder,
        shape = CardShape,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
            Text(
                value,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF1F2937)
            )
        }
    }
}

@Composable
private fun RoomCard(
    nick: String,
    rid: String,
    title: String,
    online: String,
    living: Boolean,
    recording: Boolean,
    recordWanted: Boolean,
    monitoring: Boolean,
    quality: String,
    spec: StreamSpec,
    status: String,
    bytes: Long,
    startAt: Long,
    now: Long,
    sessionDir: String?,
    coverPath: String?,
    cover: Bitmap?,
    avatar: Bitmap?,
    onStartMonitor: () -> Unit,
    onStopMonitor: () -> Unit,
    onToggleRecord: () -> Unit,
    onOpenDir: () -> Unit,
    onPurePlay: () -> Unit,
    aRouteFailed: Boolean,
    onFallback: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = CardBorder,
        shape = CardShape,
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            // 头部：头像 + 昵称 + 房间号 + 状态
            Row(verticalAlignment = Alignment.CenterVertically) {
                val avatarBmp = remember(avatar) { avatar?.asImageBitmap() }
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFE8F0FF)),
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
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF2E6BE6)
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        nick,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Pill("抖音", Color(0xFFFDECEF), Color(0xFFE0245E))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "房间ID ${rid.ifBlank { "-" }}",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.outline
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "频率 ${Prefs.pollSec}s",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
                Pill(
                    text = when {
                        recording -> "录制中"
                        recordWanted -> "待录"
                        living -> "直播中"
                        monitoring -> "监听中"
                        else -> "未监听"
                    },
                    bg = when {
                        recording -> Color(0xFFFDECEF)
                        recordWanted -> Color(0xFFFFF7E6)
                        living -> Color(0xFFE8F7EC)
                        monitoring -> Color(0xFFEEF2FF)
                        else -> Color(0xFFF1F3F5)
                    },
                    fg = when {
                        recording -> Color(0xFFE0245E)
                        recordWanted -> Color(0xFFB45309)
                        living -> Color(0xFF1F9254)
                        monitoring -> Color(0xFF2E6BE6)
                        else -> Color(0xFF6B7280)
                    }
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 10.dp),
                color = Color(0xFFF0F1F4)
            )

            // 封面：优先用内存里的（没开录也有图），其次用归档目录里存下来的 jpg
            val bmp = remember(cover, coverPath) {
                cover?.asImageBitmap() ?: coverPath?.let { path ->
                    runCatching { BitmapFactory.decodeFile(path) }.getOrNull()?.asImageBitmap()
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(150.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF111827)),
                contentAlignment = Alignment.Center
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = "直播间封面",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text("暂无封面", fontSize = 12.sp, color = Color(0xFF9CA3AF))
                }
            }

            Spacer(Modifier.height(10.dp))

            Text(
                title.ifBlank { "当前未开播" },
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(Modifier.height(8.dp))

            Row {
                Metric("开始时间", if (startAt > 0) timeText(startAt) else "—", Modifier.weight(1f))
                Metric("当前在线", online.ifBlank { "-" }, Modifier.weight(1f))
                Metric("清晰度", Quality.zh(quality), Modifier.weight(1f))
            }

            Spacer(Modifier.height(8.dp))

            // 录制状态条（对应 PC 端「录制状态: 蓝光 ｜ 正在录制 ｜ 已录制 …」那一行）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFFF8F9FB))
                    .border(1.dp, Color(0xFFEEF0F3), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("录制状态", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        recording -> "正在录制"
                        recordWanted -> "等待开播录制"
                        monitoring -> "仅监听"
                        else -> "未录制"
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = when {
                        recording -> Color(0xFFE0245E)
                        recordWanted -> Color(0xFFB45309)
                        monitoring -> Color(0xFF2E6BE6)
                        else -> Color(0xFF6B7280)
                    }
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    if (recording && startAt > 0) {
                        "已录制 ${durationText(now - startAt)} ｜ ${"%.1f".format(bytes / 1024.0 / 1024.0)} MB"
                    } else {
                        status
                    },
                    fontSize = 11.sp,
                    color = Color(0xFF4B5563)
                )
            }

            // 录制中实时显示流规格：分辨率 · 帧率 · 编码 · 实测码率 · 音频
            if (recording && !spec.isEmpty) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "流规格：${spec.text()}",
                    fontSize = 11.sp,
                    color = Color(0xFF4B5563),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFFF8F9FB))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }

            if (sessionDir != null) {                Spacer(Modifier.height(6.dp))
                Text(
                    "保存路径：$sessionDir",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(top = 10.dp, bottom = 10.dp),
                color = Color(0xFFF0F1F4)
            )

            // 监听、录制各自一个键：没开就是"开始…"，开着就是"停止…"，互斥不会点错
            // 录制键只在直播真的开起来后才出现（或正在录、待录时保留，方便随时停）
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (monitoring) {
                    OutlinedButton(onClick = onStopMonitor, modifier = Modifier.weight(1f)) {
                        Text("停止监听", fontSize = 13.sp, color = Color(0xFFE0245E))
                    }
                } else {
                    Button(onClick = onStartMonitor, modifier = Modifier.weight(1f)) {
                        Text("开始监听", fontSize = 13.sp)
                    }
                }
                if (recordWanted) {
                    OutlinedButton(onClick = onToggleRecord, modifier = Modifier.weight(1f)) {
                        Text("停止录制", fontSize = 13.sp, color = Color(0xFFE0245E))
                    }
                } else if (living) {
                    Button(onClick = onToggleRecord, modifier = Modifier.weight(1f)) {
                        Text("开始录制", fontSize = 13.sp)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            // 只有 A 路（纯 HTTP 接口）取流失败时才在卡片上露出兜底入口
            if (aRouteFailed) {
                OutlinedButton(onClick = onFallback, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "兜底取流（A 路取不到地址，手动抓一次）",
                        fontSize = 12.sp,
                        color = Color(0xFFB45309)
                    )
                }
                Spacer(Modifier.height(8.dp))
            }

            // 纯享播放：与 PC 端一致，只在直播中露出，直接播纯视频流、可按清晰度切换
            if (living) {
                OutlinedButton(onClick = onPurePlay, modifier = Modifier.fillMaxWidth()) {
                    Text("纯享播放", fontSize = 13.sp)
                }
                Spacer(Modifier.height(8.dp))
            }

            OutlinedButton(onClick = onOpenDir, modifier = Modifier.fillMaxWidth()) {
                Text("打开录像目录", fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, fontSize = 10.sp, color = MaterialTheme.colorScheme.outline)
        Spacer(Modifier.height(2.dp))
        Text(
            value,
            fontSize = 12.sp,
            color = Color(0xFF1F2937),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun timeText(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(ms))

private fun durationText(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = total % 3600 / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

private fun openBatterySettings(ctx: Context) {
    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    if (runCatching { ctx.startActivity(intent) }.isFailure) {
        Toast.makeText(ctx, "未找到电池优化设置", Toast.LENGTH_SHORT).show()
    }
}

/** 申请「所有文件访问」，录像才能直接落到 /storage/emulated/0 公共目录 */
private fun openStorageSettings(ctx: Context) {
    if (Archive.hasAllFiles()) {
        Toast.makeText(ctx, "已授权，录像存放在 ${Archive.root().absolutePath}", Toast.LENGTH_LONG).show()
        return
    }
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${ctx.packageName}")
        )
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    }
    if (runCatching { ctx.startActivity(intent) }.isFailure) {
        Toast.makeText(ctx, "未找到存储权限设置页", Toast.LENGTH_SHORT).show()
    }
}
