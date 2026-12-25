package cn.zhangheng.dylive.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * 极简全局状态：P0 阶段不做 Room / DI，UI 直接订阅这里的 Flow。
 */
object AppState {

    val status = MutableStateFlow("空闲")
    val living = MutableStateFlow(false)
    val logs = MutableStateFlow<List<String>>(emptyList())
    val sessionDir = MutableStateFlow<String?>(null)
    val bytes = MutableStateFlow(0L)
    val quality = MutableStateFlow("-")

    private val manualUrl = AtomicReference<String?>(null)
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun log(msg: String) {
        // 同时在 logcat 里留一份：adb logcat -s DyLive，真机排查不用盯着屏幕
        Log.i("DyLive", msg)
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
