package cn.zhangheng.dylive.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import cn.zhangheng.dylive.WebFallbackActivity
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.service.MonitorService
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val ctx = LocalContext.current
    var rid by remember { mutableStateOf(Prefs.webRid) }

    val status by AppState.status.collectAsState()
    val living by AppState.living.collectAsState()
    val bytes by AppState.bytes.collectAsState()
    val quality by AppState.quality.collectAsState()
    val logs by AppState.logs.collectAsState()
    val sessionDir by AppState.sessionDir.collectAsState()

    val notifPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("直播监听录制 · P0") }) }
    ) { inner ->
        Column(
            modifier = Modifier
                .padding(inner)
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            OutlinedTextField(
                value = rid,
                onValueChange = { input ->
                    val cleaned = input.filter { it.isDigit() }.take(20)
                    rid = cleaned
                    Prefs.webRid = cleaned
                },
                label = { Text("抖音直播间号") },
                placeholder = { Text("live.douyin.com/ 后面那串数字") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = {
                        Prefs.webRid = rid
                        MonitorService.start(ctx)
                    },
                    enabled = rid.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) { Text("开始监听") }

                OutlinedButton(
                    onClick = { MonitorService.stop(ctx) },
                    modifier = Modifier.weight(1f)
                ) { Text("停止") }
            }

            Spacer(Modifier.height(10.dp))

            StatusCard(status, living, bytes, quality, sessionDir)

            Spacer(Modifier.height(10.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = { ctx.startActivity(Intent(ctx, WebFallbackActivity::class.java)) },
                    modifier = Modifier.weight(1f)
                ) { Text("兜底取流", fontSize = 13.sp) }

                OutlinedButton(
                    onClick = { openBatterySettings(ctx) },
                    modifier = Modifier.weight(1f)
                ) { Text("电池优化", fontSize = 13.sp) }

                OutlinedButton(
                    onClick = { shareNewest(ctx) },
                    modifier = Modifier.weight(1f)
                ) { Text("导出录像", fontSize = 13.sp) }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                "运行日志",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.outline
            )
            Spacer(Modifier.height(4.dp))

            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(logs) { line ->
                    Text(
                        text = line,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(vertical = 1.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusCard(
    status: String,
    living: Boolean,
    bytes: Long,
    quality: String,
    sessionDir: String?
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row {
                Text(
                    text = if (living) "● 直播中" else "○ 未开播",
                    color = if (living) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Spacer(Modifier.weight(1f))
                Text(quality, fontSize = 12.sp)
            }
            Spacer(Modifier.height(6.dp))
            Text("状态：$status", fontSize = 13.sp)
            Text("已写：${bytes / 1024 / 1024} MB", fontSize = 13.sp)
            if (sessionDir != null) {
                Text(
                    "目录：${sessionDir.substringAfterLast("/records/")}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

private fun openBatterySettings(ctx: Context) {
    val pkg = ctx.packageName
    val candidates = listOf(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
    )
    for (i in candidates) {
        if (runCatching { ctx.startActivity(i) }.isSuccess) return
    }
}

private fun shareNewest(ctx: Context) {
    val root = File(Prefs.recordRoot(), "records")
    val newest = root.walkTopDown()
        .filter { it.isFile && (it.extension == "mp4" || it.extension == "flv") }
        .maxByOrNull { it.lastModified() }

    if (newest == null) {
        Toast.makeText(ctx, "还没有录像文件", Toast.LENGTH_SHORT).show()
        return
    }

    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", newest)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = if (newest.extension == "mp4") "video/mp4" else "video/x-flv"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(send, "导出 ${newest.name}"))
}
