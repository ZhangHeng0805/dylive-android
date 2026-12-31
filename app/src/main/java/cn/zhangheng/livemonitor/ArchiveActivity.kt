package cn.zhangheng.livemonitor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import cn.zhangheng.livemonitor.core.AppState
import cn.zhangheng.livemonitor.core.Archive
import cn.zhangheng.livemonitor.core.Prefs
import cn.zhangheng.livemonitor.ui.Panel
import cn.zhangheng.livemonitor.ui.PanelCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录像目录页：App 内直接翻归档目录，点 mp4 就交给系统播放器。
 *
 * 之所以不全靠系统文件管理器：Android 11 起第三方 App 不能直接 VIEW
 * `content://.../document/...`（SecurityException），必须先走一次 SAF 授权。
 * 所以这里做成两层：默认 App 内浏览；点「系统管理器」才弹一次目录授权，授权后直达。
 */
class ArchiveActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                ArchiveScreen(onExit = { finish() })
            }
        }
    }
}

@Composable
private fun ArchiveScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val root = remember { Archive.root() }
    // 进来时的落地目录：直播/录制中直接进当天日期目录，否则进该主播自己的目录
    val startDir = remember {
        val rid = AppState.webRid.value.ifBlank { Prefs.webRid }
        val nick = AppState.nickName.value.ifBlank { Prefs.cachedNick(rid) }
        val session = AppState.sessionDir.value?.let { File(it) }
        val room = if (rid.isNotBlank() || nick.isNotBlank()) Archive.roomDir(nick, rid) else null
        val today = room?.let { File(it, Archive.dateDir(System.currentTimeMillis())) }
        when {
            session != null && session.isDirectory -> session
            // 在播但还没开录：当天有目录（今天录过）就进日期目录，没有就停在主播目录
            (AppState.living.value || AppState.recording.value) && today != null && today.isDirectory -> today
            room != null && room.isDirectory -> room
            else -> root
        }
    }
    var dir by remember { mutableStateOf(startDir) }
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(dir, reload) {
        entries = withContext(Dispatchers.IO) {
            dir.listFiles()?.toList().orEmpty().sortedWith(
                compareByDescending<File> { it.isDirectory }.thenByDescending { it.lastModified() }
            )
        }
    }

    // 一次性把当前目录（或它是 Download 子目录时的 Download）授权给系统文件管理器
    val treePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val kept = runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }.isSuccess
            if (!kept) AppState.log("目录授权未能长期保留，下次还需再授权一次")
            Prefs.archiveTreeUri = uri.toString()
            if (!Archive.openInFileManager(ctx, uri, dir)) {
                Toast.makeText(ctx, "已授权，但当前目录不在授权范围内", Toast.LENGTH_LONG).show()
            }
        }
    }

    val title = if (dir == root) Archive.APP_DIR else dir.name
    val canUp = dir.absolutePath != root.absolutePath && dir.absolutePath.startsWith(root.absolutePath)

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
                            .clickable {
                                if (canUp) dir = (dir.parentFile ?: root) else onExit()
                            }
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Text(
                            if (canUp) "↑ 上级" else "← 返回",
                            fontSize = 11.sp,
                            color = Panel.Primary,
                            fontWeight = FontWeight.Medium
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "直播记录 · $title",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Panel.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            dir.absolutePath,
                            fontSize = 9.sp,
                            color = Panel.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    MiniButton("刷新") { reload++ }
                    Spacer(Modifier.width(6.dp))
                    MiniButton("文件管理器") {
                        val saved = Prefs.archiveTreeUri
                            .takeIf { it.isNotBlank() }
                            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        if (saved == null || !Archive.openInFileManager(ctx, saved, dir)) {
                            Toast.makeText(ctx, "请选择 Download 目录授权一次", Toast.LENGTH_LONG).show()
                            treePicker.launch(null)
                        }
                    }
                }
                HorizontalDivider(color = Panel.Line)
            }
        }
    ) { pad ->
        PanelCard(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(12.dp)
        ) {
            LazyColumn(Modifier.fillMaxSize()) {
                if (entries.isEmpty()) {
                    item {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 60.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("这个目录还是空的", fontSize = 11.sp, color = Panel.Muted)
                        }
                    }
                }
                items(entries) { f ->
                    FileRow(f) {
                        if (f.isDirectory) dir = f else openFile(ctx, f)
                    }
                    HorizontalDivider(color = Panel.Line, modifier = Modifier.padding(start = 40.dp))
                }
                item { Spacer(Modifier.height(12.dp)) }
            }
        }
    }
}

/** 页头里的小胶囊按钮（PC 的 .btn-sm 尺寸） */
@Composable
private fun MiniButton(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Color.White)
            .border(1.dp, Panel.Line, RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 10.sp, color = Panel.Sub, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun FileRow(f: File, onClick: () -> Unit) {
    val kind = remember(f.name, f.isDirectory, f.extension) { kindOf(f) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FileIcon(kind)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                f.name,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = Panel.Text
            )
            Spacer(Modifier.height(2.dp))
            Text(
                if (f.isDirectory) "${kindLabel(kind)} · ${timeText(f.lastModified())}"
                else "${kindLabel(kind)} · ${sizeText(f.length())} · ${timeText(f.lastModified())}",
                fontSize = 9.sp,
                color = Panel.Muted
            )
        }
    }
}

/** 归档目录里会出现的几类东西：目录 / 录像 / 截图 / 日志 / 其它 */
private enum class FileKind { DIR, VIDEO, IMAGE, LOG, OTHER }

private fun kindOf(f: File): FileKind = when {
    f.isDirectory -> FileKind.DIR
    f.extension.equals("mp4", true) || f.extension.equals("flv", true) -> FileKind.VIDEO
    f.extension.lowercase(Locale.ROOT) in setOf("jpg", "jpeg", "png", "webp") -> FileKind.IMAGE
    f.extension.lowercase(Locale.ROOT) in setOf("log", "txt") -> FileKind.LOG
    else -> FileKind.OTHER
}

private fun kindLabel(k: FileKind): String = when (k) {
    FileKind.DIR -> "文件夹"
    FileKind.VIDEO -> "录像"
    FileKind.IMAGE -> "图片"
    FileKind.LOG -> "日志"
    FileKind.OTHER -> "文件"
}

/**
 * 类型图标：圆角小方块 + 自绘图形，底色沿用 PC 面板的 soft 色，
 * 一眼区分 目录（紫夹子）/ 录像（紫播放）/ 截图（绿相框）/ 日志（灰三横线）。
 */
@Composable
private fun FileIcon(kind: FileKind) {
    val fg = when (kind) {
        FileKind.DIR, FileKind.VIDEO -> Panel.Primary
        FileKind.IMAGE -> Panel.Ok
        else -> Panel.Sub
    }
    val bg = when (kind) {
        FileKind.DIR, FileKind.VIDEO -> Panel.SoftPrimary
        FileKind.IMAGE -> Panel.SoftOk
        else -> Panel.SoftGray
    }
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(15.dp)) {
            val w = size.width
            val h = size.height
            val stroke = w * 0.11f
            when (kind) {
                FileKind.DIR -> {
                    // 后面的标签片 + 前面的夹子主体
                    drawRoundRect(fg, Offset(0f, h * 0.2f), Size(w * 0.52f, h * 0.24f), CornerRadius(w * 0.08f))
                    drawRoundRect(fg, Offset(0f, h * 0.34f), Size(w, h * 0.52f), CornerRadius(w * 0.12f))
                }
                FileKind.VIDEO -> {
                    val p = Path().apply {
                        moveTo(w * 0.33f, h * 0.22f)
                        lineTo(w * 0.78f, h * 0.5f)
                        lineTo(w * 0.33f, h * 0.78f)
                        close()
                    }
                    drawPath(p, fg)
                }
                FileKind.IMAGE -> {
                    drawRoundRect(
                        fg, Offset(stroke / 2, stroke / 2), Size(w - stroke, h - stroke),
                        CornerRadius(w * 0.16f), style = Stroke(stroke)
                    )
                    drawCircle(fg, w * 0.085f, Offset(w * 0.33f, h * 0.33f))
                    val p = Path().apply {
                        moveTo(w * 0.14f, h * 0.74f)
                        lineTo(w * 0.38f, h * 0.48f)
                        lineTo(w * 0.56f, h * 0.64f)
                        lineTo(w * 0.7f, h * 0.52f)
                        lineTo(w * 0.86f, h * 0.74f)
                    }
                    drawPath(p, fg, style = Stroke(stroke * 0.85f))
                }
                else -> {
                    // 日志 / 其它：三行文字线，长度不一
                    listOf(0.3f to 0.86f, 0.5f to 0.86f, 0.7f to 0.58f).forEach { (y, xe) ->
                        drawLine(fg, Offset(w * 0.14f, h * y), Offset(w * xe, h * y), strokeWidth = stroke)
                    }
                }
            }
        }
    }
}

private fun sizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

private fun timeText(ms: Long): String =
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(ms))

/** 交给系统播放器/查看器打开（FileProvider 授权） */
private fun openFile(ctx: Context, f: File) {
    val uri = runCatching {
        FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
    }.getOrNull()
    if (uri == null) {
        Toast.makeText(ctx, "无法打开：${f.name}", Toast.LENGTH_SHORT).show()
        return
    }
    val mime = when (f.extension.lowercase(Locale.ROOT)) {
        "mp4" -> "video/mp4"
        "flv" -> "video/x-flv"
        "jpg", "jpeg" -> "image/jpeg"
        "log", "txt" -> "text/plain"
        else -> "*/*"
    }
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (runCatching { ctx.startActivity(intent) }.isFailure) {
        Toast.makeText(ctx, "没有能打开 ${f.extension} 的应用", Toast.LENGTH_SHORT).show()
    }
}
