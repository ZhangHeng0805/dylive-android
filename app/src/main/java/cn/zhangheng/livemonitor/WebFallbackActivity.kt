package cn.zhangheng.livemonitor

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cn.zhangheng.livemonitor.core.AppState
import cn.zhangheng.livemonitor.core.Prefs
import cn.zhangheng.livemonitor.core.Quality
import cn.zhangheng.livemonitor.resolve.Resolvers
import cn.zhangheng.livemonitor.service.MonitorService

/**
 * B 路兜底：用真实 WebView 打开直播间，拦截页面自己发出的 flv 请求拿地址。
 * 只在 A 路（纯 HTTP 接口）被风控挡住时，卡片上才会露出入口。
 *
 * 这里刻意让页面**能整页看到、能双指缩放**：用户要先在页面上把清晰度切到想要的档
 * （切一次页面就会重新请求一次 flv），再点右上「用这个流开录」，所以取的是**最后一次**
 * 抓到的地址，而不是第一次。
 */
class WebFallbackActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_RID = "cn.zhangheng.livemonitor.extra.RID"

        fun intent(ctx: android.content.Context, rid: String): android.content.Intent =
            android.content.Intent(ctx, WebFallbackActivity::class.java)
                .putExtra(EXTRA_RID, rid)
    }

    /** 每次请求 flv 都覆盖，保证用的是用户最后选的那档清晰度 */
    private var latest: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 兜底取流是按房间的：从卡片进来时带着这张卡片的房间号，别串到别的直播间上
        val rid = intent.getStringExtra(EXTRA_RID)?.trim()?.ifBlank { null } ?: Prefs.webRid
        if (rid.isBlank()) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
        }

        // Android 15+ 强制 edge-to-edge：自己让出状态栏和手势条，别让顶部按钮钻进状态栏
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(12.dp, 6.dp, 8.dp, 6.dp)
            setBackgroundColor(Color.parseColor("#1F2937"))
        }
        val status = TextView(this).apply {
            text = "正在打开直播间…"
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 11f
        }
        bar.addView(
            status,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )

        val useBtn = Button(this).apply {
            text = "用这个流开录"
            textSize = 11f
            isAllCaps = false
            isEnabled = false
            setOnClickListener {
                val u = latest ?: return@setOnClickListener
                isEnabled = false
                status.text = "正在确认清晰度…"
                // 网页里的清晰度菜单是给鼠标 hover 用的，触屏基本点不出来；
                // 所以这里再问一次 A 路接口：能拿到就换成最高档，拿不到才用页面抓到的这条
                Thread {
                    val best = runCatching {
                        kotlinx.coroutines.runBlocking { Resolvers.resolve(rid) }
                    }.getOrNull()?.streams?.firstOrNull()
                    val pick = best?.url ?: u
                    AppState.captureStreamUrl(rid, pick)
                    runOnUiThread {
                        Toast.makeText(
                            this@WebFallbackActivity,
                            if (best != null) "已用最高清晰度（${Quality.zh(best.quality)}）开录"
                            else "已用页面抓到的流开录",
                            Toast.LENGTH_SHORT
                        ).show()
                        MonitorService.startRecord(this@WebFallbackActivity, rid)
                        finish()
                    }
                }.start()
            }
        }
        bar.addView(useBtn)

        val closeBtn = Button(this).apply {
            text = "关闭"
            textSize = 11f
            isAllCaps = false
            setOnClickListener { finish() }
        }
        bar.addView(closeBtn)

        val web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = Resolvers.UA
            // 整页铺满屏幕 + 允许双指缩放：桌面版页面不这么设会"字大得离谱、菜单点不到"
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = 100
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (url.contains(".flv", true) || url.contains("flv_pull", true)) {
                    latest = url
                    runOnUiThread {
                        status.text = "已抓到直播流：点右侧按钮，自动取能拿到的最高清晰度"
                        useBtn.isEnabled = true
                    }
                }
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (latest == null) status.text = "页面已加载：点一下画面起播，双指可缩放"
            }
        }

        // 按平台拼页面地址：抖音 live.douyin.com/<id>、B站 live.bilibili.com/<id>
        web.loadUrl(Resolvers.pageUrl(rid))

        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private val Int.dp: Int
        get() = (this * resources.displayMetrics.density).toInt()
}
