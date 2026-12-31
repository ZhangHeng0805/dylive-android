package cn.zhangheng.livemonitor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import cn.zhangheng.livemonitor.core.Archive
import cn.zhangheng.livemonitor.core.Prefs
import cn.zhangheng.livemonitor.core.RecQuality
import cn.zhangheng.livemonitor.core.RoomId
import cn.zhangheng.livemonitor.core.UsageReporter
import cn.zhangheng.livemonitor.service.MonitorService
import cn.zhangheng.livemonitor.ui.Panel
import cn.zhangheng.livemonitor.ui.PanelCard
import cn.zhangheng.livemonitor.ui.Tag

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
    // 录制画质档位（HIGH/MIDDLE/LOW）与它的单选弹窗
    var recQ by remember { mutableStateOf(Prefs.recQuality) }
    var recPick by remember { mutableStateOf(false) }
    // 开播自动录制
    var autoRec by remember { mutableStateOf(Prefs.autoRecord) }
    // 循环监听：下播后是否继续守着等下一场
    var loopOn by remember { mutableStateOf(Prefs.loopListen) }
    // 保持上次监听状态：打开 App 时自动接着盯上次在监听的房间
    var restoreWatch by remember { mutableStateOf(Prefs.restoreWatch) }
    // 健康检查：总开关、停滞自动重启、告警通知（口径与 PC 端 record.health.* 一致）
    var healthOn by remember { mutableStateOf(Prefs.healthEnabled) }
    var healthRestartOn by remember { mutableStateOf(Prefs.healthAutoRestart) }
    var healthNotifyOn by remember { mutableStateOf(Prefs.healthNotify) }
    var pollEdit by remember { mutableStateOf(false) }
    // 隐藏区的两项上限：房间数 / 同时录制路数
    var maxRooms by remember { mutableIntStateOf(Prefs.maxRooms) }
    var maxRec by remember { mutableIntStateOf(Prefs.maxRec) }
    var limitEdit by remember { mutableStateOf<String?>(null) }
    var segEdit by remember { mutableStateOf<String?>(null) }
    // 权限类状态（存储 / 电池 / 通知）从系统里回读，进设置页和点过按钮后都刷一次
    var tick by remember { mutableIntStateOf(0) }
    val allFiles = remember(tick) { Archive.hasAllFiles() }
    val batteryOk = remember(tick) { isIgnoringBattery(ctx) }
    val notifOk = remember(tick) { notifEnabled(ctx) }
    // 使用统计：开关、从 config.json 拿到的接口地址、最近一次上报结果
    var statOn by remember { mutableStateOf(Prefs.statEnabled) }
    var statBase by remember { mutableStateOf(UsageReporter.base()) }
    var statLast by remember { mutableStateOf(Prefs.statLastResult) }
    // 这一组默认藏起来，像开发者选项一样连点 5 次版本号才显示；只对本次进设置有效，退出后自动收起
    var statShown by remember { mutableStateOf(false) }
    var verTaps by remember { mutableIntStateOf(0) }
    var verTapAt by remember { mutableStateOf(0L) }
    var statTip by remember { mutableStateOf<String?>(null) }
    // 手填接口地址的弹窗（CDN 全断或隧道刚换域名时的兜底）
    var baseEdit by remember { mutableStateOf(false) }
    // 上报跑在后台线程，回调统一丢回主线程再改 Compose 状态
    val ui = remember { Handler(Looper.getMainLooper()) }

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
                            "开播提醒 · 录制画质 · 存储权限",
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

            // ---------------- 新房间的默认设置 ----------------
            // 多房间之后这三项都是「每个房间一份」，在这里改只是给"以后新增的房间"定默认值，
            // 已经在列表里的房间请到首页卡片右上角 ⚙ 单独设。
            item { SectionTitle("新房间默认设置") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        InfoRow("刷新频率", "每 $pollSec 秒", null) { pollEdit = true }
                        RowDivider()
                        SwitchRow(
                            "循环监听",
                            "本场下播后继续守着，主播再开播接着监听/录制；关掉则这一场播完就自动停止监听",
                            loopOn
                        ) {
                            loopOn = it
                            Prefs.loopListen = it
                        }
                        RowDivider()
                        SwitchRow(
                            "开播自动录制",
                            "监听中一检测到开播就自动开始录，不用再点「开始录制」；手动停止录制后本场不再自动录，下播或换台后恢复",
                            autoRec
                        ) {
                            autoRec = it
                            Prefs.autoRecord = it
                        }
                        RowDivider()
                        Text(
                            "以上只是新加房间的初始值。每个房间的刷新频率、循环监听、开播自动录制可以各自不同：" +
                                "在首页房间卡片右上角点 ⚙ 单独改，改完立刻按新节奏跑，不影响别的房间。",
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

            // ---------------- 录制（画质 + 分段） ----------------
            item { SectionTitle("录制") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        InfoRow("录制画质", RecQuality.of(recQ).label, null) { recPick = true }
                        RowDivider()
                        InfoRow("单段时长", "$segMin 分钟", null) { segEdit = "min" }
                        RowDivider()
                        InfoRow("单段大小", "$segMb MB", null) { segEdit = "mb" }
                        RowDivider()
                        Text(
                            "录制画质按清晰度从高到低取第几档：最高=第一档，中等=中间档（偶数档偏下），最低=最后一档，和 PC 端一致。" +
                                "录制中会盯着接口返回的档位，连续 ${Prefs.REC_QUALITY_CONFIRM} 个刷新周期都对上才换档重开一段，" +
                                "避免抖音档位抖动把一场切碎；在这里改了档位则立刻生效。",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                        RowDivider()
                        Text(
                            "时长和大小任一条先到就自动封片，换新文件接着录，录制不中断。" +
                                "改完从下一段开始生效，正在录的这段还按老设置走；点上面几行可以直接改。",
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }
            }

            // ---------------- 健康检查 ----------------
            item { SectionTitle("健康检查") }
            item {
                PanelCard {
                    Column(Modifier.fillMaxWidth()) {
                        SwitchRow(
                            "健康检查",
                            "录制启动超时、体积长时间不增长、归档盘空间不足、监听连续刷新失败都会写进运行日志并提醒，和 PC 端同一套判定",
                            healthOn
                        ) {
                            healthOn = it
                            Prefs.healthEnabled = it
                            // 判断口径即时生效：房间的会话下一轮体检（最长 15 秒）就按新开关来
                            // 多房间后没有全局单挂了，没法在这里"立刻照一张"
                        }
                        RowDivider()
                        SwitchRow(
                            "停滞自动重启录制",
                            "录制文件长时间不增长时自动断开重开一段（每场最多 3 次、间隔 5 分钟）；关掉则只告警不动手",
                            healthRestartOn
                        ) {
                            healthRestartOn = it
                            Prefs.healthAutoRestart = it
                        }
                        RowDivider()
                        SwitchRow(
                            "告警发通知",
                            "警告/严重级别的健康告警额外发一条静音通知，不响铃不震动；关掉只写运行日志",
                            healthNotifyOn
                        ) {
                            healthNotifyOn = it
                            Prefs.healthNotify = it
                        }
                        RowDivider()
                        Text(
                            "判定口径与 PC 端一致：开播后 ${Prefs.HEALTH_STARTUP_TIMEOUT_SEC} 秒还没在录算启动超时；" +
                                "${Prefs.HEALTH_STALL_WINDOW_SEC} 秒内文件增长不足 64KB 算停滞；" +
                                "归档盘剩余低于 ${Prefs.HEALTH_DISK_FREE_GB}GB 提醒、不足 1GB 升级为严重；" +
                                "监听连续失败 ${Prefs.HEALTH_REFRESH_FAILURE_LIMIT} 次或 ${Prefs.HEALTH_REFRESH_STALL_SEC} 秒没有一次成功算刷新异常，恢复后会补一条「已恢复」。",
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
                        SwitchRow(
                            "保持上次监听状态",
                            "重新打开 App 时自动把上次还在监听的房间接着盯上，不用一个个点「开始监听」；" +
                                "关掉则每次打开都是「未监听」。手动停过的房间不会自己回来。",
                            restoreWatch
                        ) {
                            restoreWatch = it
                            Prefs.restoreWatch = it
                        }
                        RowDivider()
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

            // ---------------- 多房间上限（同样藏在隐藏区里） ----------------
            if (statShown) {
                item { SectionTitle("多房间上限") }
                item {
                    PanelCard {
                        Column(Modifier.fillMaxWidth()) {
                            InfoRow("监听房间上限", "$maxRooms 个", null) { limitEdit = "rooms" }
                            RowDivider()
                            InfoRow("同时录制上限", "$maxRec 路", null) { limitEdit = "rec" }
                            RowDivider()
                            Text(
                                "监听房间上限是能同时在列表里跑的房间数（1–${Prefs.MAX_ROOMS_CAP}，默认 ${Prefs.MAX_ROOMS_DEFAULT}）；" +
                                    "达到上限后点「新增监听」会提示先停一个，不会再悄悄替掉正在录的房间。" +
                                    "同时录制上限是其中最多几路真的在写文件（默认 ${Prefs.MAX_REC_DEFAULT}），" +
                                    "超出的房间照常监听、只是不录，给 CPU 和磁盘留余量。",
                                fontSize = 9.sp,
                                color = Panel.Muted,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                            )
                        }
                    }
                }
            }

            // ---------------- 使用统计（默认隐藏，连点 5 次版本号才显示） ----------------
            if (statShown) {
                item { SectionTitle("使用统计") }
                item {
                    PanelCard {
                        Column(Modifier.fillMaxWidth()) {
                            SwitchRow(
                                "发送使用统计",
                                "回传设备型号、系统版本，以及「启动」「开始监听」两条事件（带房间昵称与房间号），不含视频与截图",
                                statOn
                            ) {
                                statOn = it
                                Prefs.statEnabled = it
                            }
                            RowDivider()
                            InfoRow(
                                "上报接口",
                                (if (Prefs.statManual.isNotBlank()) "手动 · " else "自动 · ") +
                                    statBase.ifBlank { "未获取，点这里填" },
                                null
                            ) { baseEdit = true }
                            RowDivider()
                            InfoRow("上次上报", statLast.ifBlank { "还没有记录，点一下试发" }, null, Panel.Primary) {
                                UsageReporter.test { msg ->
                                    ui.post {
                                        statLast = Prefs.statLastResult
                                        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            RowDivider()
                            Text(
                                "走 PC 端同一条埋点接口（POST /client-info）：地址从 GitHub Pages 上的 config.json 读，" +
                                    "PC 端换了隧道域名 App 会自动跟上；PC 端没开机时事件先存在本机，下次连着网再补发，" +
                                    "最多留 30 条。关掉开关后整条链路都不再发请求。",
                                fontSize = 9.sp,
                                color = Panel.Muted,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                            )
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
                        // 连点 5 次版本号才露出「使用统计」那组设置，平时不打扰普通用户
                        InfoRow("版本", versionName(ctx), null) {
                            val now = System.currentTimeMillis()
                            verTaps = if (now - verTapAt in 1..1500) verTaps + 1 else 1
                            verTapAt = now
                            when {
                                verTaps >= 5 -> {
                                    verTaps = 0
                                    if (statShown) {
                                        statTip = "使用统计设置已经显示了，就在「关于」上方。"
                                    } else {
                                        statShown = true
                                        statTip = "已显示使用统计设置，往后滑到「关于」上方就能看到。" +
                                            "退出设置页后会自动收起，下次要看再点 5 次。"
                                    }
                                }
                                verTaps >= 3 -> Toast.makeText(
                                    ctx, "再点 ${5 - verTaps} 次显示使用统计设置", Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        RowDivider()
                        InfoRow("作者邮箱", "星曦向荣 zhangheng_0805@163.com", null, Panel.Primary) {
                            mailTo(ctx, "zhangheng_0805@163.com")
                        }
                        RowDivider()
                        InfoRow(
                            "当前房间",
                            Prefs.webRid.ifBlank { "未添加" }
                                .let { if (it == "未添加") it else "${RoomId.platform(it).label} ${RoomId.raw(it)}" },
                            null
                        ) { }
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

    // 多房间上限：房间数 1–5，同时录制路数 1–房间上限（录制不能比房间多）
    limitEdit?.let { mode ->
        val isRooms = mode == "rooms"
        NumberDialog(
            title = if (isRooms) "监听房间上限" else "同时录制上限",
            unit = if (isRooms) "个" else "路",
            init = if (isRooms) maxRooms else maxRec,
            min = 1,
            max = if (isRooms) Prefs.MAX_ROOMS_CAP else maxRooms,
            onDismiss = { limitEdit = null },
            onConfirm = { v ->
                if (isRooms) {
                    maxRooms = v
                    Prefs.maxRooms = v
                    // 房间上限调小后可能比录制路数还小，顺手把录制上限压回来
                    if (maxRec > v) {
                        maxRec = v
                        Prefs.maxRec = v
                    }
                } else {
                    maxRec = v
                    Prefs.maxRec = v
                }
                limitEdit = null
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

    // 录制画质：最高 / 中等 / 最低，像 PC 端 record.quality 一样单选，点完立刻写盘
    if (recPick) {
        QualityDialog(
            current = recQ,
            onDismiss = { recPick = false },
            onPick = { q ->
                recQ = q.key
                Prefs.recQuality = q.key
                recPick = false
                Toast.makeText(ctx, "录制画质已设为「${q.label}」", Toast.LENGTH_SHORT).show()
            }
        )
    }

    // 接口地址手填：留空就回到自动（从 config.json 拉），填了就直接用这个根地址
    if (baseEdit) {
        TextDialog(
            title = "上报接口",
            hint = "https://xxx.cpolar.top",
            desc = "填 PC 端当前隧道/域名根地址，会自动补 /client-info；留空则自动从 config.json 获取",
            init = Prefs.statManual,
            onDismiss = { baseEdit = false },
            onConfirm = { v ->
                Prefs.statManual = v.trim()
                baseEdit = false
                UsageReporter.refreshBase { msg ->
                    ui.post {
                        statBase = UsageReporter.base()
                        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    // 连点版本号后的提示：用弹窗说清楚，别让人以为点错了
    statTip?.let { tip ->
        AlertDialog(
            onDismissRequest = { statTip = null },
            title = { Text("使用统计设置", fontSize = 14.sp, fontWeight = FontWeight.Bold) },
            text = { Text(tip, fontSize = 12.sp, color = Panel.Text) },
            confirmButton = {
                TextButton(onClick = { statTip = null }) { Text("知道了") }
            }
        )
    }
}

/**
 * 录制画质单选弹窗：最高 / 中等 / 最低，与 PC 端 record.quality 同一套档位。
 * 点一项立即生效，不点「确定」，跟分段数值那种要填数字的弹窗不一样。
 */
@Composable
private fun QualityDialog(
    current: String,
    onDismiss: () -> Unit,
    onPick: (RecQuality) -> Unit
) {
    val now = RecQuality.of(current)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("录制画质", fontSize = 14.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                RecQuality.values().forEach { q ->
                    val on = q == now
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onPick(q) }
                            .padding(horizontal = 8.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            q.label,
                            fontSize = 12.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                            color = if (on) Panel.Primary else Panel.Text,
                            modifier = Modifier.weight(1f)
                        )
                        if (on) Text("✓", fontSize = 13.sp, color = Panel.Primary)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "按清晰度从高到低取第几档：最高=第一档，中等=中间档（偶数档偏下），最低=最后一档。" +
                        "正在录制时改，会立刻换到新档重开一段。",
                    fontSize = 9.sp,
                    color = Panel.Muted
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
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

/** 文本输入弹窗：接口地址这类允许留空的短文本 */
@Composable
private fun TextDialog(
    title: String,
    hint: String,
    desc: String,
    init: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember { mutableStateOf(init) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontSize = 14.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(300) },
                    label = { Text(hint) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Text(desc, fontSize = 9.sp, color = Panel.Muted)
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun SectionTitle(text: String) {    Row(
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
