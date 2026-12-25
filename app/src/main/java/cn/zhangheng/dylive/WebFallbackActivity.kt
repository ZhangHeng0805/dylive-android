package cn.zhangheng.dylive

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import cn.zhangheng.dylive.core.AppState
import cn.zhangheng.dylive.core.Prefs
import cn.zhangheng.dylive.resolve.DouyinResolver

/**
 * B 路兜底：用真实 WebView 打开直播间，拦截页面自己发出的 flv 请求拿地址。
 * 只在 A 路（纯 HTTP 接口）被风控挡住时用；抓到地址后回到主界面，服务会立刻开录。
 */
class WebFallbackActivity : ComponentActivity() {

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rid = Prefs.webRid
        if (rid.isBlank()) {
            finish()
            return
        }

        val web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = DouyinResolver.UA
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
                    AppState.captureStreamUrl(url)
                }
                return null
            }
        }

        web.loadUrl("https://live.douyin.com/$rid")
        setContentView(web)
    }
}
