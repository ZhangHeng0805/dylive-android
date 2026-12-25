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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArchiveScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val root = remember { Archive.root() }
    var dir by remember {
        mutableStateOf(
            AppState.sessionDir.value
                ?.let { File(it) }
                ?.takeIf { it.isDirectory }
                ?: root
        )
    }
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
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            dir.absolutePath,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    TextButton(onClick = {
                        if (canUp) dir = (dir.parentFile ?: root) else onExit()
                    }) { Text(if (canUp) "↑ 上级" else "← 返回", fontSize = 12.sp) }
                },
                actions = {
                    TextButton(onClick = { reload++ }) { Text("刷新", fontSize = 12.sp) }
                    TextButton(onClick = {
                        val saved = Prefs.archiveTreeUri
                            .takeIf { it.isNotBlank() }
                            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        if (saved == null || !Archive.openInFileManager(ctx, saved, dir)) {
                            Toast.makeText(ctx, "请选择 Download 目录授权一次", Toast.LENGTH_LONG).show()
                            treePicker.launch(null)
                        }
                    }) { Text("系统管理器", fontSize = 12.sp) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(horizontal = 8.dp)
        ) {
            if (entries.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) {
                        Text("这个目录还是空的", fontSize = 12.sp, color = Color(0xFF9CA3AF))
                    }
                }
            }
            items(entries) { f ->
                FileRow(f) {
                    if (f.isDirectory) dir = f else openFile(ctx, f)
                }
                HorizontalDivider(color = Color(0xFFEDEFF3))
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun FileRow(f: File, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            if (f.isDirectory) "📁" else "🎬",
            fontSize = 16.sp
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                f.name,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = Color(0xFF1F2937)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                if (f.isDirectory) "文件夹"
                else "${sizeText(f.length())} · ${timeText(f.lastModified())}",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.outline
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
