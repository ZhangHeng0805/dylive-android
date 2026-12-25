package cn.zhangheng.dylive

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.core.Quality
import cn.zhangheng.dylive.resolve.DouyinResolver
import cn.zhangheng.dylive.resolve.StreamOption
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 纯享播放（对齐 PC 端房卡里的「纯享播放」）：
 * 不打开抖音网页，直接用接口给的 flv 地址播纯视频流，顶部显示主播/标题，底部按中文名切清晰度。
 */
class PlayActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_RID = "rid"

        fun intent(ctx: Context, rid: String): Intent =
            Intent(ctx, PlayActivity::class.java).putExtra(EXTRA_RID, rid)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rid = intent.getStringExtra(EXTRA_RID).orEmpty().ifBlank { Prefs.webRid }
        // 全屏黑底播放：观影时不闪状态栏，屏幕常亮
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            MaterialTheme {
                PlayScreen(rid) { finish() }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayScreen(rid: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var streams by remember { mutableStateOf<List<StreamOption>>(emptyList()) }
    var currentCode by remember { mutableStateOf("") }
    var currentOption by remember { mutableStateOf<StreamOption?>(null) }
    var switchJob by remember { mutableStateOf<Job?>(null) }
    var autoRetried by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var buffering by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(true) }
    var showBar by remember { mutableStateOf(true) }

    val nick by AppState.nickName.collectAsState()
    val title by AppState.title.collectAsState()

    val exo = remember {
        ExoPlayer.Builder(ctx).build().apply {
            playWhenReady = true
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    // 换台/换清晰度都重设 MediaSource；播放器跟活动同生共死
    fun play(option: StreamOption) {
        currentCode = option.quality
        currentOption = option
        Prefs.playQuality = option.quality
        buffering = true
        error = null
        autoRetried = false
        switchJob?.cancel()
        switchJob = scope.launch {
            // 换档先彻底停掉旧的并等解码器/渲染面释放，否则这块 MTK 平板会直接 DECODING_FAILED
            if (exo.mediaItemCount > 0) {
                exo.stop()
                exo.clearMediaItems()
                delay(200)
            }
            val ds = DefaultHttpDataSource.Factory()
                .setUserAgent(DouyinResolver.UA)
                .setDefaultRequestProperties(
                    mapOf(
                        "Referer" to "https://live.douyin.com/$rid",
                        "Accept-Language" to "zh-CN,zh;q=0.9"
                    )
                )
                .setAllowCrossProtocolRedirects(true)
            val item = MediaItem.fromUri(option.url)
            val source = if (option.isHls) {
                HlsMediaSource.Factory(ds).createMediaSource(item)
            } else {
                ProgressiveMediaSource.Factory(ds, DefaultExtractorsFactory())
                    .createMediaSource(item)
            }
            exo.setMediaSource(source, true)
            exo.prepare()
            exo.playWhenReady = true
        }
    }

    /** 直播流地址会过期，所以每次进页面 / 手动重试 / 切档找不到时都重问一次接口 */
    fun reload(prefer: String) {
        loading = true
        error = null
        scope.launch {
            val r = DouyinResolver.resolve(rid)
            loading = false
            if (!r.living || r.streams.isEmpty()) {
                error = r.error ?: "没拿到直播流地址"
                return@launch
            }
            if (r.nickName.isNotBlank()) AppState.nickName.value = r.nickName
            if (r.title.isNotBlank()) AppState.title.value = r.title
            if (r.userCount.isNotBlank()) AppState.online.value = r.userCount
            // flv 优先（和 PC 的 FLV 播放器一致），没有 flv 才退回 hls
            streams = r.streams.filter { !it.isHls }.ifEmpty { r.streams }
            val target = streams.firstOrNull { it.quality.equals(prefer, true) } ?: streams.first()
            play(target)
        }
    }

    DisposableEffect(exo) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING
                playing = exo.isPlaying
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlayerError(e: PlaybackException) {
                buffering = false
                // 换档时偶发解码器没释放干净：自动重建一次，不打断观看
                if (!autoRetried && (e.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                            e.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)) {
                    autoRetried = true
                    currentOption?.let { play(it) }
                    return
                }
                error = "播放失败：${e.errorCodeName}"
            }
        }
        exo.addListener(listener)
        onDispose {
            exo.removeListener(listener)
            exo.release()
        }
    }

    LaunchedEffect(rid) { reload(Prefs.playQuality) }

    // 控制条 8 秒自动收起来，点画面再叫出来（留够时间点清晰度）
    LaunchedEffect(showBar, loading) {
        if (showBar && !loading) {
            delay(8000)
            showBar = false
        }
    }

    val qualities = remember(streams) { streams.map { it.quality }.distinct() }

    Scaffold(containerColor = Color.Black) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .background(Color.Black)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { showBar = !showBar }
        ) {
            AndroidView(
                factory = { c ->
                    PlayerView(c).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                        player = exo
                    }
                },
                update = { it.player = exo },
                modifier = Modifier.fillMaxSize()
            )

            if (loading || buffering) {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .height(32.dp)
                        .width(32.dp)
                )
            }

            if (error != null) {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        error!!,
                        color = Color(0xFFE5E7EB),
                        fontSize = 13.sp,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { reload(currentCode) }) {
                            Text("重试", fontSize = 13.sp)
                        }
                        OutlinedButton(onClick = onClose) { Text("退出", fontSize = 13.sp) }
                    }
                }
            }

            // ---------------- 顶部：返回 + 主播信息 + 播放/暂停 ----------------
            if (showBar) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x99000000))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "‹",
                        color = Color.White,
                        fontSize = 26.sp,
                        modifier = Modifier
                            .clickable { onClose() }
                            .padding(horizontal = 8.dp)
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            nick.ifBlank { "抖音直播间" },
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            title.ifBlank { "纯享播放" },
                            color = Color(0xFFCBD5E1),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (playing) "⏸" else "▶",
                        color = Color.White,
                        fontSize = 18.sp,
                        modifier = Modifier
                            .clickable {
                                if (playing) exo.pause() else exo.play()
                                playing = !playing
                            }
                            .padding(horizontal = 10.dp)
                    )
                }
            }

            // ---------------- 底部：清晰度（中文名，按档位从高到低） ----------------
            if (showBar && qualities.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color(0x99000000))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        "清晰度 · 纯享播放（房间 ${rid}）",
                        color = Color(0xFF9CA3AF),
                        fontSize = 10.sp
                    )
                    Spacer(Modifier.height(6.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(qualities) { code ->
                            QualityChip(
                                label = Quality.zh(code),
                                selected = code == currentCode
                            ) {
                                if (code != currentCode) {
                                    val option = streams.firstOrNull { it.quality == code }
                                    if (option != null) play(option) else reload(code)
                                }
                            }
                        }
                    }
                }
            }

            if (!showBar) {
                Surface(
                    color = Color(0x66000000),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp)
                ) {
                    Text(
                        Quality.zh(currentCode),
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun QualityChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) Color(0xFF2E6BE6) else Color(0x33FFFFFF)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Text(
            label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}
