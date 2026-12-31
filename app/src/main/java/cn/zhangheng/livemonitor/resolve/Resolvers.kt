package cn.zhangheng.livemonitor.resolve

import cn.zhangheng.livemonitor.core.LivePlatform
import cn.zhangheng.livemonitor.core.RoomId

/**
 * 平台分派层：所有「问房间状态 / 取流地址」的地方都走这里，不再直接怼 [DouyinResolver]。
 *
 * 会话、纯享播放、手动刷新、兜底页都只认编码后的 rid（`232551178364` / `bili:21452505`），
 * 加平台时只在这里加一个分支，其它模块不用改。
 */
object Resolvers {

    /** 两个平台共用一个桌面 Chrome UA；哔哩哔哩 CDN 与抖音接口都认它 */
    const val UA: String = DouyinResolver.UA

    suspend fun resolve(rid: String): ResolveResult = when (RoomId.platform(rid)) {
        LivePlatform.DOUYIN -> DouyinResolver.resolve(RoomId.raw(rid))
        LivePlatform.BILIBILI -> BilibiliResolver.resolve(RoomId.raw(rid))
    }

    /** 拉流/取图要带的 Referer：抖音是站点根，哔哩哔哩是具体房间页（不带会被 CDN 拦） */
    fun referer(rid: String): String = when (RoomId.platform(rid)) {
        LivePlatform.DOUYIN -> DouyinResolver.REFERER
        LivePlatform.BILIBILI -> BilibiliResolver.referer(RoomId.raw(rid))
    }

    /** 网页兜底页 / 进直播间用的地址 */
    fun pageUrl(rid: String): String = when (RoomId.platform(rid)) {
        LivePlatform.DOUYIN -> "https://live.douyin.com/${RoomId.raw(rid)}"
        LivePlatform.BILIBILI -> BilibiliResolver.pageUrl(RoomId.raw(rid))
    }
}
