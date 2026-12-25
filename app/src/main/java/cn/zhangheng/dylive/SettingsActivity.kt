package cn.zhangheng.dylive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.zhangheng.dylive.core.Archive
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.service.MonitorService
import cn.zhangheng.dylive.ui.Panel
import cn.zhangheng.dylive.ui.PanelCard
import cn.zhangheng.dylive.ui.Tag

/**
 * 设置页：开播/下播提醒、存储与权限、后台运行、关于。
 * 首页原来那排「存储 / 电池」按钮收进这里，首页只留主操作。
 */
class SettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                SettingsScreen(onExit = { finish() })
            }
        }
    }
}

@Composable
private fun SettingsScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    var notifyLive by remember { mutableStateOf(Prefs.notifyLive) }
    var notifyOffline by remember { mutableStateOf(Prefs.notifyOffline) }
    var notifySound by remember { mutableStateOf(Prefs.notifySound) }
    var notifyVibrate by remember { mutableStateOf(Prefs.notifyVibrate) }
    // 录制分段：时长（分钟）/ 大小（MB），两条上限任一到点就封片换新文件
    var segMin by remember { mutableIntStateOf(Prefs.segMin) }
    var segMb by remember { mutableIntStateOf(Prefs.segMb) }
    // 监听刷新间隔（秒）
    var pollSec by remember { mutableIntStateOf(Prefs.pollSec) }
    var pollEdit by remember { mutableStateOf(false) }
    var segEdit by remember { mutableStateOf<String?>(null) }
    // 权限类状态（存储 / 电池 / 通知）从系统里回读，进设置页和点过按钮后都刷一次
    var tick by remember { mutableIntStateOf(0) }
    val allFiles = remember(tick) { Archive.hasAllFiles() }
    val batteryOk = remember(tick) { isIgnoringBattery(ctx) }
    val notifOk = remember(tick) { notifEnabled(ctx) }

    Scaffold(
        containerColor = Panel.Bg,
        topBar = {
            Column(
                Modifier
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .background(Color.White)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .clickable(onClick = onExit)
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Text("← 返回", fontSize = 11.sp, color = Panel.Primary, fontWeight = FontWeight.Medium)
                    }
                    Spacer(Modifier.width(6.dp))
                    Column(Modifier.weight(1f)) {
                        Text("设置", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "开播提醒 · 录制分段 · 存储权限",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Tag(
                        if (notifOk) "通知已开启" else "通知被关闭",
                        if (notifOk) Panel.Ok else Panel.Danger,
                        if (notifOk) Panel.SoftOk else Panel.SoftDanger,
                        9
                    )
                }
                HorizontalDivider(color = Panel.Line)
            }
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

            // ---------------- 监听刷新 ----------------
            item { SectionTitle("监听刷新") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        InfoRow("刷新频率", "每 $pollSec 秒", null) { pollEdit = true }
                        RowDivider()
                        Text(
                            "没开播时每隔这么久问一次抖音「开播了吗」，开播后按同样节奏刷新在线人数、点赞数等数据。" +
                                "默认 60 秒、最短 30 秒；间隔越短越及时，但太频繁容易触发风控。改完下一轮等待就用新值，正在进行的监听不用重启。",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }
            }

            // ---------------- 开播 / 下播提醒 ----------------
            item { SectionTitle("开播 / 下播提醒") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        SwitchRow(
                            "开播提醒",
                            "主播一开播就发通知，不用一直盯着面板",
                            notifyLive
                        ) {
                            notifyLive = it
                            Prefs.notifyLive = it
                        }
                        RowDivider()
                        SwitchRow(
                            "下播提醒",
                            "主播下播时发通知（自己点「停止监听」不算下播）",
                            notifyOffline
                        ) {
                            notifyOffline = it
                            Prefs.notifyOffline = it
                        }
                        RowDivider()
                        SwitchRow(
                            "铃声",
                            "提醒时播放系统提示音",
                            notifySound
                        ) {
                            notifySound = it
                            Prefs.notifySound = it
                        }
                        RowDivider()
                        SwitchRow(
                            "震动",
                            "提醒时震动一下（两声短震）",
                            notifyVibrate
                        ) {
                            notifyVibrate = it
                            Prefs.notifyVibrate = it
                        }
                        RowDivider()
                        Text(
                            "铃声和震动都关掉时，只在通知栏留一条静音提醒。系统设置里若把「开播下播提醒」渠道关掉，这里也不会响。",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                        RowDivider()
                        LinkRow("发送测试提醒（5 秒后弹出，先回桌面等）") {
                            ctx.startService(
                                Intent(ctx, MonitorService::class.java)
                                    .setAction(MonitorService.ACTION_TEST_EVENT)
                            )
                            Toast.makeText(ctx, "5 秒后发提醒，先回到桌面看效果", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            if (!notifOk) {
                item {
                    PanelCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("系统通知权限未开启", fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Panel.Danger)
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "没权限的话开播/下播提醒发不出来",
                                    fontSize = 9.sp,
                                    color = Panel.Muted
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            ActionChip("去开启") {
                                openAppNotificationSettings(ctx)
                                tick++
                            }
                        }
                    }
                }
            }

            // ---------------- 录制分段 ----------------
            item { SectionTitle("录制分段") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        InfoRow("单段时长", "$segMin 分钟", null) { segEdit = "min" }
                        RowDivider()
                        InfoRow("单段大小", "$segMb MB", null) { segEdit = "mb" }
                        RowDivider()
                        Text(
                            "时长和大小任一条先到就自动封片，换新文件接着录，录制不中断。" +
                                "改完从下一段开始生效，正在录的这段还按老设置走；点上面两行可以直接改。",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }
            }

            // ---------------- 存储 ----------------
            item { SectionTitle("存储") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        InfoRow(
                            "录像保存位置",
                            if (allFiles) Archive.root().absolutePath else Archive.root().absolutePath + "（应用私有目录）",
                            if (allFiles) "已授权" to Panel.Ok else "未授权" to Panel.Danger
                        ) { }
                        RowDivider()
                        Text(
                            "授权「所有文件访问」后，录像直接落在系统 Download/【星曦向荣】直播监听工具，数据线和文件管理器都能看到；没授权则先存应用私有目录。",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                        RowDivider()
                        LinkRow(if (allFiles) "重新设置存储权限" else "授予「所有文件访问」") {
                            openStorageSettings(ctx)
                            tick++
                        }
                        RowDivider()
                        LinkRow("打开归档目录") {
                            ctx.startActivity(Intent(ctx, ArchiveActivity::class.java))
                        }
                    }
                }
            }

            // ---------------- 后台运行 ----------------
            item { SectionTitle("后台运行") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        InfoRow(
                            "电池优化",
                            if (batteryOk) "已加入白名单，长时间监听不会被掐断"
                            else "未加入白名单，锁屏后可能被系统掐断",
                            if (batteryOk) "已忽略" to Panel.Ok else "未设置" to Panel.Warn
                        ) { }
                        RowDivider()
                        Text(
                            "部分机型还要在「应用管理」里允许自启动、后台运行，否则锁屏后轮询会停。",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                        RowDivider()
                        LinkRow("电池优化设置") {
                            openBatterySettings(ctx)
                            tick++
                        }
                        RowDivider()
                        LinkRow("应用通知设置") {
                            openAppNotificationSettings(ctx)
                            tick++
                        }
                    }
                }
            }

            // ---------------- 关于 ----------------
            item { SectionTitle("关于") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        InfoRow("应用", "星曦向荣直播监听（安卓版）", null) { }
                        RowDivider()
                        InfoRow("版本", versionName(ctx), null) { }
                        RowDivider()
                        InfoRow("作者邮箱", "星曦向荣 zhangheng_0805@163.com", null, Panel.Primary) {
                            mailTo(ctx, "zhangheng_0805@163.com")
                        }
                        RowDivider()
                        InfoRow("当前房间", Prefs.webRid.ifBlank { "未添加" }, null) { }
                    }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    // 刷新频率：10～3600 秒，改完下一轮等待就换新节奏
    if (pollEdit) {
        NumberDialog(
            title = "刷新频率",
            unit = "秒",
            init = pollSec,
            min = Prefs.POLL_MIN,
            max = Prefs.POLL_MAX,
            onDismiss = { pollEdit = false },
            onConfirm = { v ->
                pollSec = v
                Prefs.pollSec = v
                pollEdit = false
            }
        )
    }

    // 分段数值编辑：弹出数字输入，只要求不小于下限，上限不设
    segEdit?.let { mode ->
        val isMin = mode == "min"
        NumberDialog(
            title = if (isMin) "单段时长" else "单段大小",
            unit = if (isMin) "分钟" else "MB",
            init = if (isMin) segMin else segMb,
            min = if (isMin) Prefs.SEG_MIN_FLOOR else Prefs.SEG_MB_FLOOR,
            onDismiss = { segEdit = null },
            onConfirm = { v ->
                if (isMin) {
                    segMin = v
                    Prefs.segMin = v
                } else {
                    segMb = v
                    Prefs.segMb = v
                }
                segEdit = null
            }
        )
    }
}

/** 数字输入弹窗：只收数字，落在 [min, max] 区间内才能确定；max 不传就是不设上限 */
@Composable
private fun NumberDialog(
    title: String,
    unit: String,
    init: Int,
    min: Int,
    max: Int = Int.MAX_VALUE,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit
) {
    var text by remember { mutableStateOf(init.toString()) }
    val n = text.toIntOrNull()
    val ok = n != null && n >= min && n <= max
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontSize = 14.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { s -> text = s.filter { it.isDigit() }.take(6) },
                    label = { Text(unit) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    (if (max == Int.MAX_VALUE) "最小 $min $unit，上限不设" else "可填 $min–$max $unit") +
                        if (!ok && text.isNotEmpty()) "，当前值不合适" else "",
                    fontSize = 9.sp,
                    color = if (!ok && text.isNotEmpty()) Panel.Danger else Panel.Muted
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { n?.let(onConfirm) }, enabled = ok) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun SectionTitle(text: String) {
    Row(
        modifier = Modifier.padding(horizontal = 2.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Panel.Text)
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(color = Panel.Line, modifier = Modifier.padding(start = 12.dp))
}

@Composable
private fun SwitchRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Panel.Text)
            Spacer(Modifier.height(2.dp))
            Text(desc, fontSize = 9.sp, color = Panel.Muted)
        }
        Spacer(Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = Panel.Primary,
                checkedBorderColor = Panel.Primary,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = Color(0xFFD7DAE3),
                uncheckedBorderColor = Color(0xFFD7DAE3)
            )
        )
    }
}

@Composable
private fun InfoRow(
    title: String,
    value: String,
    badge: Pair<String, Color>?,
    valueColor: Color = Panel.Muted,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 11.sp, color = Panel.Text, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(10.dp))
        Text(
            value,
            fontSize = 10.sp,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (badge != null) {
            Spacer(Modifier.width(8.dp))
            Tag(badge.first, badge.second, if (badge.second == Panel.Ok) Panel.SoftOk else Panel.SoftWarn, 9)
        }
    }
}

/** 唤起系统邮件应用写新邮件；没有邮件应用时退化成提示 */
private fun mailTo(ctx: Context, address: String) {
    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$address"))
    try {
        ctx.startActivity(intent)
    } catch (e: Exception) {
        Toast.makeText(ctx, "没找到可用的邮件应用，请手动发到 $address", Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun LinkRow(text: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, fontSize = 11.sp, color = Panel.Primary, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
        Text("›", fontSize = 13.sp, color = Panel.Muted)
    }
}

@Composable
private fun ActionChip(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Panel.Primary)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 10.sp, color = Color.White, fontWeight = FontWeight.Medium)
    }
}

private fun versionName(ctx: Context): String = runCatching {
    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "-"
}.getOrDefault("-")

private fun isIgnoringBattery(ctx: Context): Boolean = runCatching {
    val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
    pm.isIgnoringBatteryOptimizations(ctx.packageName)
}.getOrDefault(false)

private fun notifEnabled(ctx: Context): Boolean {
    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    return runCatching { nm.areNotificationsEnabled() }.getOrDefault(true)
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

private fun openBatterySettings(ctx: Context) {
    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    if (runCatching { ctx.startActivity(intent) }.isFailure) {
        Toast.makeText(ctx, "未找到电池优化设置", Toast.LENGTH_SHORT).show()
    }
}

private fun openAppNotificationSettings(ctx: Context) {
    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    }
    if (runCatching { ctx.startActivity(intent) }.isFailure) {
        Toast.makeText(ctx, "未找到通知设置页", Toast.LENGTH_SHORT).show()
    }
}
