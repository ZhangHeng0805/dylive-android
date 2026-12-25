package cn.zhangheng.dylive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Archive
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.ui.Panel
import cn.zhangheng.dylive.ui.PanelCard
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
            Column(Modifier.background(Color.White)) {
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
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            if (f.isDirectory) "📁" else "🎬",
            fontSize = 15.sp
        )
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
                if (f.isDirectory) "文件夹"
                else "${sizeText(f.length())} · ${timeText(f.lastModified())}",
                fontSize = 9.sp,
                color = Panel.Muted
            )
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
