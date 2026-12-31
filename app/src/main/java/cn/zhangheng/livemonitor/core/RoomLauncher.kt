package cn.zhangheng.livemonitor.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.widget.Toast
import cn.zhangheng.livemonitor.resolve.BilibiliResolver

/**
 * 「进入直播间」：先找客户端，客户端不在（或唤不起）再交给浏览器。
 *
 * 抖音普通版和极速版都注册了 `snssdk1128://` 这层 scheme，用 webview 入口带上直播间网址，
 * 客户端会自己落到「直播」页，比直接拼内部 room_id 稳（内部 id 和 web_rid 不是一个数）。
 *
 * 哔哩哔哩客户端注册的是 `bilibili://live/<room_id>`，直接就是直播间页；
 * 万一这个 deeplink 在当前版本上唤不起，再用 https 地址指定客户端打开（落到 App 内网页），
 * 最后才交给浏览器——浏览器也优先用系统默认的那个，免得每次都弹「打开方式」让人挑。
 */
object RoomLauncher {
    private const val PKG_DOUYIN = "com.ss.android.ugc.aweme"
    private const val PKG_DOUYIN_LITE = "com.ss.android.ugc.aweme.lite"
    private const val PKG_BILI = "tv.danmaku.bili"

    fun openLive(ctx: Context, rid: String) {
        if (rid.isBlank()) {
            Toast.makeText(ctx, "还没有直播间号，先点「新增直播监听」", Toast.LENGTH_SHORT).show()
            return
        }
        val id = RoomId.raw(rid)
        Log.i("LiveMonitor", "进入直播间 ${RoomId.display(rid)}")
        when (RoomId.platform(rid)) {
            LivePlatform.DOUYIN -> openDouyin(ctx, id)
            LivePlatform.BILIBILI -> openBilibili(ctx, id)
        }
    }

    private fun openDouyin(ctx: Context, rid: String) {
        val web = "https://live.douyin.com/$rid"

        // 1) 装了客户端：走 App 内 webview 打开同一个直播间地址
        val pkg = when {
            installed(ctx, PKG_DOUYIN) -> PKG_DOUYIN
            installed(ctx, PKG_DOUYIN_LITE) -> PKG_DOUYIN_LITE
            else -> ""
        }
        Log.i("LiveMonitor", "进入直播间：抖音客户端 $pkg")
        if (pkg.isNotEmpty()) {
            val deeplink = "snssdk1128://webview?url=" + Uri.encode(web)
            if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(deeplink)).setPackage(pkg), "抖音 deeplink")) return
            // deeplink 唤不起：让客户端自己打开这个网页
            if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(web)).setPackage(pkg), "抖音 App 内网页")) return
        }

        // 2) 没装客户端 / 唤不起：交给浏览器
        openWeb(ctx, web)
    }

    private fun openBilibili(ctx: Context, roomId: String) {
        val web = BilibiliResolver.pageUrl(roomId)

        // 1) 装了哔哩哔哩客户端：bilibili://live/<room_id> 直达直播间
        val hasApp = installed(ctx, PKG_BILI)
        Log.i("LiveMonitor", "进入直播间：哔哩哔哩客户端 installed=$hasApp")
        if (hasApp) {
            val deeplink = "bilibili://live/$roomId"
            if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(deeplink)).setPackage(PKG_BILI), "哔哩哔哩 deeplink")) return
            // deeplink 唤不起：让客户端自己打开直播间网页（App 内 webview）
            if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(web)).setPackage(PKG_BILI), "哔哩哔哩 App 内网页")) return
        }

        // 2) 浏览器
        openWeb(ctx, web)
    }

    /**
     * 交给浏览器打开：优先用系统当前默认的那个（指定包名就不会弹「打开方式」），
     * 没有默认浏览器时挑一个常见的（系统浏览器 / Chrome 类），再不行才让系统自己选。
     */
    private fun openWeb(ctx: Context, url: String) {
        val web = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pkg = defaultBrowser(ctx, web) ?: preferredBrowser(ctx, web)
        Log.i("LiveMonitor", "进入直播间：浏览器 $pkg")
        if (pkg != null && start(ctx, Intent(web).setPackage(pkg), "浏览器($pkg)")) return
        if (start(ctx, web, "浏览器(任意)")) return
        Toast.makeText(ctx, "没找到可用的浏览器，请手动打开 $url", Toast.LENGTH_LONG).show()
    }

    /** 系统默认浏览器；返回的是系统选择器（没有默认浏览器）时给 null */
    private fun defaultBrowser(ctx: Context, web: Intent): String? {
        val res = runCatching {
            ctx.packageManager.resolveActivity(web, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull() ?: return null
        val pkg = res.activityInfo?.packageName ?: return null
        return pkg.takeIf {
            it != ctx.packageName &&
                !it.contains("ResolverActivity", true) &&
                it != "android"
        }
    }

    /** 没有默认浏览器：按常见浏览器优先挑一个，尽量不弹选择器 */
    private fun preferredBrowser(ctx: Context, web: Intent): String? {
        val cands = runCatching {
            ctx.packageManager.queryIntentActivities(web, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName }
                .filter { it != ctx.packageName }
                .distinct()
        }.getOrDefault(emptyList())
        if (cands.isEmpty()) return null
        // 系统自带浏览器 > Chrome 系 > 其他浏览器 > 随便一个，尽量落到「正经浏览器」上
        return cands.firstOrNull { it == "com.android.browser" }
            ?: cands.firstOrNull { it.contains("chrome", true) }
            ?: cands.firstOrNull { it.contains("browser", true) || it.contains("webkit", true) }
            ?: cands.first()
    }

    private fun installed(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    /** 起来就 true；失败把异常类名记一行日志，真机上排查跳转问题不用猜 */
    private fun start(ctx: Context, intent: Intent, what: String): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            ctx.startActivity(intent)
            true
        }.onFailure {
            Log.w("LiveMonitor", "进入直播间 · $what 启动失败：${it.javaClass.simpleName} ${it.message}")
        }.getOrDefault(false)
    }
}
