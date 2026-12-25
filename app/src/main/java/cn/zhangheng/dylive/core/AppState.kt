package cn.zhangheng.dylive.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * 极简全局状态：P0 阶段不做 Room / DI，UI 直接订阅这里的 Flow。
 * 字段按 PC 端「直播监听面板」的房间卡片口径组织，方便两边界面对齐。
 */
object AppState {

    val status = MutableStateFlow("空闲")
    val living = MutableStateFlow(false)
    val recording = MutableStateFlow(false)
    val logs = MutableStateFlow<List<String>>(emptyList())

    /** 本场录像目录（Android/data/.../【星曦向荣】直播监听工具/抖音/主播[房间号]/日期） */
    val sessionDir = MutableStateFlow<String?>(null)
    val bytes = MutableStateFlow(0L)
    val quality = MutableStateFlow("-")

    val nickName = MutableStateFlow("")
    val title = MutableStateFlow("")
    val coverUrl = MutableStateFlow("")

    /** 封面下好后的本地路径，UI 直接解码显示 */
    val coverPath = MutableStateFlow<String?>(null)

    /** 主播头像本地路径（缓存目录，不进归档） */
    val avatarPath = MutableStateFlow<String?>(null)
    val online = MutableStateFlow("-")
    val startAt = MutableStateFlow(0L)

    /** 当前监听的房间号 */
    val webRid = MutableStateFlow("")

    /** 监听日志落地点：服务里挂上去，AppState.log 会顺手写进 xxx监听.log */
    @Volatile
    var fileSink: ((String) -> Unit)? = null

    private val manualUrl = AtomicReference<String?>(null)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun log(msg: String) {
        // 同时在 logcat 里留一份：adb logcat -s DyLive，真机排查不用盯着屏幕
        Log.i("DyLive", msg)
        fileSink?.invoke(msg)
        val line = "${fmt.format(Date())}  $msg"
        logs.value = (logs.value + line).takeLast(300)
    }

    /** 兜底页捕获到 flv 地址后放到这里，Service 下一轮优先使用。 */
    fun captureStreamUrl(u: String) {
        if (manualUrl.get() == null) {
            manualUrl.set(u)
            log("兜底页捕获流地址：${u.take(90)}…")
        }
    }

    fun peekStreamUrl(): String? = manualUrl.get()

    fun takeStreamUrl(): String? = manualUrl.getAndSet(null)
}
