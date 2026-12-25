package cn.zhangheng.dylive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaScannerConnection
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.extractor.DefaultExtractorsFactory
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Archive
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.core.Quality
import cn.zhangheng.dylive.core.StreamSpec
import cn.zhangheng.dylive.resolve.DouyinResolver
import cn.zhangheng.dylive.resolve.StreamOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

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

// 底部上拉选择框（ModalBottomSheet）在 material3 里仍标着 experimental，这里显式 opt-in
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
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

    // 播放控制器状态
    var volume by remember { mutableStateOf(1f) }
    var lastVolume by remember { mutableStateOf(1f) }
    var muted by remember { mutableStateOf(false) }
    var fillMode by remember { mutableStateOf(false) }
    /** 画面旋转角度：0 / 90 / 180 / 270，点「旋转」每次加 90° */
    var rotation by remember { mutableStateOf(0) }
    /** 全屏：隐藏规格条与控制条，只留画面；点画面唤出右上「退出全屏」 */
    var fullscreen by remember { mutableStateOf(false) }
    /** 旋转会重建 TextureView 的 surface，中间给个「旋转中」提示，避免看到残留错位画面 */
    var rotating by remember { mutableStateOf(false) }
    /** 清晰度上拉选择框：控制条第二个按钮点开后从底部弹出档位列表 */
    var qualitySheet by remember { mutableStateOf(false) }
    val qualitySheetState = rememberModalBottomSheetState()
    /** 原始视频像素宽高（来自播放器 VideoSize），画框一律按它算比例，绝不拉伸 */
    var videoW by remember { mutableStateOf(0) }
    var videoH by remember { mutableStateOf(0) }
    var texture by remember { mutableStateOf<android.view.TextureView?>(null) }

    /** 实时流规格：分辨率/帧率/编码从播放器 Format 取，帧率用真实渲染帧数统计，码率用实际下载字节算 */
    var spec by remember { mutableStateOf(StreamSpec()) }
    val frameCounter = remember { longArrayOf(0) }
    val loadBytes = remember { longArrayOf(0) }
    /** 最近 5 秒的下载字节，取平均值算码率，避免缓冲抖动让数字乱跳 */
    val byteHistory = remember { ArrayDeque<Long>() }

    val nick by AppState.nickName.collectAsState()
    val title by AppState.title.collectAsState()

    val exo = remember {
        ExoPlayer.Builder(ctx).build().apply {
            playWhenReady = true
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    // 数据源每传一段字节就累加，1 秒结算一次 → 就是直播流的实时码率
    val transfer = remember {
        object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onBytesTransferred(
                source: DataSource,
                dataSpec: DataSpec,
                isNetwork: Boolean,
                bytesTransferred: Int
            ) {
                loadBytes[0] += bytesTransferred
            }

            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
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
                .setTransferListener(transfer)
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

    /**
     * 截取当前画面一帧存成 jpg，落在和录像同一个归档目录里：
     * <root>/抖音/<主播名>[<房间号>]/<yyyy-MM-dd>/【主播名】抖音直播截帧yyyy-MM-dd HH-mm-ss.jpg
     * TextureView.bitmap 拿的是解码后的原始画面（不含旋转/铺满这些显示变换），所以截出来就是原比例。
     */
    fun captureFrame() {
        val tv = texture
        if (tv == null || !tv.isAvailable || tv.width <= 0 || tv.height <= 0) {
            Toast.makeText(ctx, "画面还没出来，稍等一下再截", Toast.LENGTH_SHORT).show()
            return
        }
        // 先按流的原始分辨率取一帧（如标清 960×720、蓝光 1920×1440），
        // 这样底图尺寸不随铺满/屏幕宽高变化，和顶部规格行对得上
        val outW = if (videoW > 0) videoW else tv.width
        val outH = if (videoH > 0) videoH else tv.height
        val raw = try {
            tv.getBitmap(outW, outH)
        } catch (e: Exception) {
            null
        }
        if (raw == null) {
            Toast.makeText(ctx, "截帧失败：取不到画面", Toast.LENGTH_SHORT).show()
            return
        }
        // 截图跟随当前看到的角度：画面转了 90/270 就把图也转过去，尺寸同步互换（宽高对调）
        val deg = ((rotation % 360) + 360) % 360
        val bmp = if (deg == 0) raw else try {
            Bitmap.createBitmap(
                raw, 0, 0, raw.width, raw.height,
                Matrix().apply { postRotate(deg.toFloat()) }, true
            )
        } catch (e: Exception) {
            raw
        }
        if (bmp !== raw) raw.recycle()
        val at = System.currentTimeMillis()
        val nickName = AppState.nickName.value
        scope.launch(Dispatchers.IO) {
            // 截图单独放「截图」子目录，免得和录像、封面、日志混在一起
            val dir = File(Archive.sessionDir(nickName, rid, at), Archive.SHOT_DIR)
            val name = "【${Archive.sanitize(nickName.ifBlank { "未知主播" }, 40)}】" +
                    "抖音直播截帧${Archive.fileTime(at)}.jpg"
            val file = File(dir, name)
            val ok = try {
                dir.mkdirs()
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                true
            } catch (e: Exception) {
                false
            }
            bmp.recycle()
            // 直接 File 写 Download 不会进媒体库，必须让扫描器登记一次，系统相册才看得到
            if (ok) {
                try {
                    MediaScannerConnection.scanFile(ctx, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
                } catch (_: Exception) {
                }
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    Toast.makeText(ctx, "已保存到相册「Download/【星曦向荣】…/截图」，文件：$name", Toast.LENGTH_LONG).show()
                    AppState.log("截帧：$name（${dir.absolutePath}）")
                } else {
                    Toast.makeText(ctx, "截帧保存失败", Toast.LENGTH_SHORT).show()
                }
            }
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

            // 原始视频宽高：画框尺寸全靠它，保证旋转/铺满都不拉伸
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoW = videoSize.width
                    videoH = videoSize.height
                }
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
        val frameListener = VideoFrameMetadataListener { _, _, _, _ -> frameCounter[0]++ }
        exo.setVideoFrameMetadataListener(frameListener)
        onDispose {
            exo.setVideoFrameMetadataListener(VideoFrameMetadataListener { _, _, _, _ -> })
            exo.removeListener(listener)
            exo.release()
        }
    }

    // 每秒刷一次规格：分辨率/编码取播放器解出的 Format，帧率=实际渲染帧数，码率=实际下载字节
    LaunchedEffect(exo) {
        var last = SystemClock.elapsedRealtime()
        while (true) {
            delay(1000)
            val now = SystemClock.elapsedRealtime()
            val dt = maxOf(1L, now - last)
            last = now
            val frames = frameCounter[0]
            val bytes = loadBytes[0]
            frameCounter[0] = 0
            loadBytes[0] = 0
            if (bytes > 0) {
                byteHistory.addLast(bytes)
                while (byteHistory.size > 5) byteHistory.removeFirst()
            }
            // 与 PC 端同口径（bytes*8/(秒*1024)，单位 kbps），再用 5 秒平均压掉缓冲抖动
            val avgBytes = if (byteHistory.isEmpty()) 0.0 else byteHistory.average()
            val v = exo.videoFormat
            val a = exo.audioFormat
            val measuredFps = Math.round(frames * 1000.0 / dt).toInt()
            spec = StreamSpec(
                width = v?.width?.takeIf { it > 0 } ?: 0,
                height = v?.height?.takeIf { it > 0 } ?: 0,
                fps = measuredFps.takeIf { it in 1..120 }
                    ?: v?.frameRate?.toInt()?.takeIf { it in 1..120 } ?: 0,
                videoCodec = videoCodecName(v),
                audioCodec = if (a != null) "AAC" else "",
                sampleRate = a?.sampleRate ?: 0,
                channels = a?.channelCount ?: 0,
                kbps = (avgBytes * 8 / 1024).toInt()
            )
        }
    }

    LaunchedEffect(rid) { reload(Prefs.playQuality) }

    // 旋转/超时兜底：转完 2 秒自动撤掉「旋转中」提示
    LaunchedEffect(rotating) {
        if (rotating) {
            delay(2000)
            rotating = false
        }
    }

    // 控制条 15 秒自动收起来（暂停时保持显示），点画面再叫出来
    LaunchedEffect(showBar, loading, playing) {
        if (showBar && !loading && playing) {
            delay(15000)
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
            // SurfaceView 不跟随 View 变换（旋转无效），所以用 TextureView 自己算画框：
            // 先按「适应/铺满」把视频比例装进逻辑画布，旋转 90/270 时画布宽高互换再绕中心转，转完正好铺满屏幕
            BoxWithConstraints(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                val turned = rotation == 90 || rotation == 270
                // 画布永远等于屏幕可用区：旋转只是绕画布中心转，不去改画布尺寸，否则转完会被裁掉
                val canvasW = maxWidth
                val canvasH = maxHeight
                val density = LocalDensity.current
                // 原始比例优先用播放器的 VideoSize（即时），拿不到才退到规格里的宽高
                val vw0 = if (videoW > 0 && videoH > 0) videoW else spec.width
                val vh0 = if (videoW > 0 && videoH > 0) videoH else spec.height
                // 还没识别出视频尺寸时先按 16:9 占位，避免除零；一旦拿到真实尺寸会立刻重排
                val vw = if (vw0 > 0) vw0.toFloat() else 16f
                val vh = if (vh0 > 0) vh0.toFloat() else 9f
                val canvasPxW = with(density) { canvasW.toPx() }
                val canvasPxH = with(density) { canvasH.toPx() }
                // 转 90/270 后视觉宽高互换，所以比例要按「互换后的框」装屏幕，才有原始比例不拉伸又不被裁
                val fit = if (fillMode) {
                    if (turned) maxOf(canvasPxW / vh, canvasPxH / vw)
                    else maxOf(canvasPxW / vw, canvasPxH / vh)
                } else {
                    if (turned) minOf(canvasPxW / vh, canvasPxH / vw)
                    else minOf(canvasPxW / vw, canvasPxH / vh)
                }
                val frameW = with(density) { (vw * fit).toDp() }
                val frameH = with(density) { (vh * fit).toDp() }
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .width(canvasW)
                        .height(canvasH)
                        .graphicsLayer { rotationZ = rotation.toFloat() },
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        factory = { c ->
                            // TextureView 不允许设背景色，黑底交给外层画布
                            android.view.TextureView(c).apply {
                                exo.setVideoTextureView(this)
                                texture = this
                            }
                        },
                        // 用 requiredWidth/Height：转 90° 时画面要比画布宽，普通 width/height 会被父约束压回去
                        modifier = Modifier.requiredWidth(frameW).requiredHeight(frameH)
                    )
                }
            }

            if (loading || buffering || rotating) {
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

            // ---------------- 顶部：规格条（常驻）+ 控制栏（全屏时全部隐藏） ----------------
            if (!fullscreen) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .background(Color(0xF2000000))
                ) {
                    // 实时规格：清晰度 ｜ 分辨率 · 帧率 · 编码 · 实时码率 · 音频
                    val specText = buildString {
                        append(Quality.zh(currentCode))
                        if (!spec.isEmpty) {
                            append(" ｜ ")
                            append(spec.text())
                        } else {
                            append(" ｜ 识别中…")
                        }
                    }
                    Text(
                        specText,
                        color = Color(0xFFE5E7EB),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 5.dp)
                    )

                    if (showBar) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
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
                        }
                    }
                }
            } else if (showBar) {
                // 全屏里点一下画面，右上角给个退出入口，几秒后自动收
                Surface(
                    color = Color(0xCC000000),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp)
                        .clickable {
                            fullscreen = false
                            showBar = true
                            (ctx as? Activity)?.requestedOrientation =
                                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                ) {
                    Text(
                        "✕  退出全屏",
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                    )
                }
            }

            // 暂停时画面正中给个大播放键，和常见播放器一致
            if (!playing && error == null && !loading) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(Color(0x99000000))
                        .clickable {
                            exo.play()
                            playing = true
                            showBar = true
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("▶", color = Color.White, fontSize = 26.sp)
                }
            }

            // ---------------- 底部：播放控制器（播放/暂停 · 音量 · 比例 · 旋转 · 全屏 · 清晰度） ----------------
            if (showBar && !fullscreen) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Color(0xF2000000))
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 8.dp)
                ) {
                    // 第一行：播放/暂停 + 音量 + 直播标识
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircleButton(if (playing) "❚❚" else "▶") {
                            if (playing) {
                                exo.pause()
                                playing = false
                                showBar = true
                            } else {
                                exo.play()
                                playing = true
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        PillButton(
                            label = if (muted || volume == 0f) "静音" else "声音",
                            active = muted || volume == 0f
                        ) {
                            muted = !muted
                            if (muted) {
                                if (volume > 0f) lastVolume = volume
                                volume = 0f
                            } else {
                                volume = if (lastVolume > 0f) lastVolume else 1f
                            }
                            exo.volume = volume
                        }
                        Slider(
                            value = volume,
                            onValueChange = { v ->
                                volume = v
                                if (v > 0f) {
                                    muted = false
                                    lastVolume = v
                                }
                                exo.volume = v
                            },
                            colors = SliderDefaults.colors(
                                thumbColor = Color.White,
                                activeTrackColor = Color.White,
                                inactiveTrackColor = Color(0x66FFFFFF)
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(10.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0x33FFFFFF))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                if (playing) "● LIVE" else "已暂停",
                                color = if (playing) Color(0xFFFF5A5F) else Color(0xFFCBD5E1),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))

                    // 第二行：清晰度（点开上拉选择框）+ 截帧 / 比例 / 旋转 / 全屏
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QualityPickButton(
                            label = Quality.zh(currentCode),
                            enabled = qualities.isNotEmpty(),
                            onClick = { qualitySheet = true }
                        )
                        Spacer(Modifier.weight(1f))
                        // 截帧：把当前画面存成 jpg，落在录像同一个日期目录里
                        ControlButton("截帧") { captureFrame() }
                        Spacer(Modifier.width(7.dp))
                        ControlButton(if (fillMode) "铺满" else "适应", active = fillMode) {
                            fillMode = !fillMode
                        }
                        Spacer(Modifier.width(7.dp))
                        // 每点一次画面顺时针转 90°：0 → 90 → 180 → 270 → 0
                        ControlButton("旋转", active = rotation != 0) {
                            rotation = (rotation + 90) % 360
                            rotating = true
                            AppState.log("画面旋转 $rotation°")
                        }
                        Spacer(Modifier.width(7.dp))
                        ControlButton("全屏") {
                            // 全屏靠屏幕方向适配画面，先把手动旋转归零，免得横屏后画面侧躺
                            if (rotation != 0) {
                                rotation = 0
                                rotating = true
                            }
                            fullscreen = true
                            showBar = false
                            // 横屏视频进全屏就把屏幕转成横屏，画面才够大；竖屏视频保持竖屏
                            val portraitVideo = videoW > 0 && videoH > videoW
                            (ctx as? Activity)?.requestedOrientation = if (portraitVideo) {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                        }
                    }
                }
            }

            if (!showBar && !fullscreen) {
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

            // ---------------- 清晰度上拉选择框：换档即切流，直播流自己会重连 ----------------
            if (qualitySheet) {
                ModalBottomSheet(
                    onDismissRequest = { qualitySheet = false },
                    sheetState = qualitySheetState,
                    containerColor = Color(0xFF15171C),
                    contentColor = Color.White,
                    scrimColor = Color(0xB3000000),
                    dragHandle = {
                        Box(
                            modifier = Modifier
                                .padding(top = 10.dp, bottom = 4.dp)
                                .width(38.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0x4DFFFFFF))
                        )
                    }
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 20.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "选择清晰度",
                                color = Color.White,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.weight(1f))
                            Text(
                                Quality.zh(currentCode),
                                color = Color(0xFF8FB4FF),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Text(
                            if (spec.isEmpty) "正在识别当前流规格…" else spec.text(),
                            color = Color(0xFF8A91A3),
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                        Spacer(Modifier.height(10.dp))
                        qualities.forEach { code ->
                            QualitySheetRow(
                                label = Quality.zh(code),
                                selected = code == currentCode,
                                onClick = {
                                    // 先收起选择框，动画结束再切流，避免切换瞬间画面跳动被框挡住
                                    scope.launch { qualitySheetState.hide() }.invokeOnCompletion {
                                        qualitySheet = false
                                        if (code != currentCode) {
                                            val option = streams.firstOrNull { it.quality == code }
                                            if (option != null) play(option) else reload(code)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Format.codecs 例如 avc1.640028 / hvc1.1.6.L120.90 → 给界面看的编码名 */
private fun videoCodecName(f: Format?): String {
    if (f == null) return ""
    val codecs = f.codecs.orEmpty()
    val profileName = when {
        codecs.startsWith("avc1") || codecs.startsWith("avc3") -> {
            val hex = codecs.split('.').getOrNull(1)
            when (hex?.toIntOrNull(16)) {
                66 -> "Baseline"
                77 -> "Main"
                100 -> "High"
                110 -> "High 10"
                122 -> "High 4:2:2"
                244 -> "High 4:4:4"
                else -> ""
            }
        }
        else -> ""
    }
    val base = when {
        codecs.startsWith("avc1") || codecs.startsWith("avc3") -> "H.264"
        codecs.startsWith("hvc1") || codecs.startsWith("hev1") -> "H.265"
        codecs.startsWith("av01") -> "AV1"
        f.sampleMimeType?.contains("avc") == true -> "H.264"
        f.sampleMimeType?.contains("hevc") == true -> "H.265"
        else -> ""
    }
    return listOf(base, profileName).filter { it.isNotBlank() }.joinToString(" ")
}

@Composable
private fun ControlButton(label: String, active: Boolean = false, onClick: () -> Unit) {
    // 固定宽高 + 描边：四个并排也不会互相抢点击区，激活态（铺满 / 已旋转）用主色标出来
    Box(
        modifier = Modifier
            .width(48.dp)
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (active) Color(0xFF2E6BE6) else Color(0x33FFFFFF))
            .border(
                1.dp,
                if (active) Color(0xFF4C86FF) else Color(0x1FFFFFFF),
                RoundedCornerShape(9.dp)
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Color.White, fontSize = 11.sp, maxLines = 1)
    }
}

/** 第一行左侧的圆形播放/暂停键 */
@Composable
private fun CircleButton(symbol: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(Color(0x33FFFFFF))
            .border(1.dp, Color(0x1FFFFFFF), CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(symbol, color = Color.White, fontSize = 12.sp, maxLines = 1)
    }
}

/** 第一行「声音 / 静音」这类小胶囊开关 */
@Composable
private fun PillButton(label: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(50))
            .background(if (active) Color(0x33FFFFFF) else Color(0x1AFFFFFF))
            .border(1.dp, Color(0x1FFFFFFF), RoundedCornerShape(50))
            .clickable { onClick() }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = if (active) Color(0xFFCBD5E1) else Color(0xFFE5E7EB),
            fontSize = 11.sp,
            maxLines = 1
        )
    }
}

/** 控制条上的清晰度入口：显示当前中文档位，点开从底部上拉选择框 */
@Composable
private fun QualityPickButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (enabled) Color(0xFF2E6BE6) else Color(0x33FFFFFF))
            .border(
                1.dp,
                if (enabled) Color(0xFF4C86FF) else Color(0x1FFFFFFF),
                RoundedCornerShape(9.dp)
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            if (enabled) "清晰度 $label" else "清晰度 -",
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
        Spacer(Modifier.width(5.dp))
        Text("▲", color = Color(0xCCFFFFFF), fontSize = 7.sp)
    }
}

/** 上拉选择框里的一行档位：选中行高亮 + 右侧对勾 */
@Composable
private fun QualitySheetRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Color(0x332E6BE6) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            color = if (selected) Color(0xFF8FB4FF) else Color(0xFFE5E7EB),
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
        Spacer(Modifier.weight(1f))
        if (selected) {
            Text("✓", color = Color(0xFF8FB4FF), fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}
