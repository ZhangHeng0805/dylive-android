package cn.zhangheng.dylive.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import cn.zhangheng.dylive.resolve.BilibiliResolver

/**
 * 「进入直播间」：能唤起客户端就用客户端打开，没装（或唤起失败）再交给浏览器。
 *
 * 抖音普通版和极速版都注册了 `snssdk1128://` 这层 scheme，用 webview 入口带上直播间网址，
 * 客户端会自己落到「直播」页，比直接拼内部 room_id 稳（内部 id 和 web_rid 不是一个数）。
 *
 * 哔哩哔哩客户端注册的是 `bilibili://live/<room_id>`，直接就是直播间页；没装就开 live.bilibili.com。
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
        if (pkg.isNotEmpty()) {
            val deeplink = "snssdk1128://webview?url=" + Uri.encode(web)
            if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(deeplink)).setPackage(pkg))) return
        }

        // 2) 没装客户端 / scheme 唤不起：交给系统浏览器
        if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(web)))) return

        Toast.makeText(ctx, "没找到可用的浏览器，请手动打开 $web", Toast.LENGTH_LONG).show()
    }

    private fun openBilibili(ctx: Context, roomId: String) {
        val web = BilibiliResolver.pageUrl(roomId)

        // 1) 装了 哔哩哔哩客户端：bilibili://live/<room_id> 直达直播间
        if (installed(ctx, PKG_BILI)) {
            val deeplink = "bilibili://live/$roomId"
            if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(deeplink)).setPackage(PKG_BILI))) return
        }

        // 2) 浏览器
        if (start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(web)))) return

        Toast.makeText(ctx, "没找到可用的浏览器，请手动打开 $web", Toast.LENGTH_LONG).show()
    }

    private fun installed(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    private fun start(ctx: Context, intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        true
    }.getOrDefault(false)
}
