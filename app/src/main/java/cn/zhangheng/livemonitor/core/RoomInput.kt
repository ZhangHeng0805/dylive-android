package cn.zhangheng.livemonitor.core

import cn.zhangheng.livemonitor.resolve.BilibiliResolver
import cn.zhangheng.livemonitor.resolve.DouyinResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * 「新增直播监听」的输入解析：不管用户粘的是什么，最后都要落到一个平台 + 房间号。
 *
 * 抖音（web_rid，一串数字）支持四种写法：
 *  1. 纯房间号：232551178364
 *  2. 直播间链接：https://live.douyin.com/232551178364（带查询参数也行）
 *  3. 分享短链：https://v.douyin.com/xxxxxx/
 *  4. App 分享口令（一整段中文夹着短链）：「7- #直播 某某的直播间 https://v.douyin.com/xxx …」
 *
 * 哔哩哔哩（room_id）支持：
 *  1. `bili:21452505`、纯房间号（对话框里把平台切到「B站」）
 *  2. 直播间链接：https://live.bilibili.com/21452505（含 /blanc/ 无号直播）
 *  3. 分享短链：https://b23.tv/xxxxxx
 *  4. 分享文案里夹着上面任意一种链接
 *
 * 短链有个坑：v.douyin.com 会 302 到移动分享页
 * `webcast.amemv.com/douyin/webcast/reflow/<内部room_id>`，那串 19 位数字是 room_id，
 * **不是** 直播间号 web_rid，页面上也搜不到 web_rid。所以还要拿 room_id 问一次
 * reflow/info 接口把 web_rid 换回来（游客态即可，见 [webRidOfRoom]）。
 */
object RoomInput {

    sealed interface Result {
        data class Ok(val rid: String) : Result
        data class Fail(val msg: String) : Result
    }

    private val urlRe = Regex("""https?://[^\s"'<>，。、；！？）】」【《》]+""", RegexOption.IGNORE_CASE)

    /** live.douyin.com/123456789 —— 唯一可信的房间号来源 */
    private val liveRidRe = Regex("""live\.douyin\.com/(\d{6,20})""", RegexOption.IGNORE_CASE)

    /** 接口/页面里偶尔会直接带 web_rid 字段 */
    private val webRidFieldRe = Regex("""web_?rid["'\s:=]+(\d{6,20})""", RegexOption.IGNORE_CASE)

    /** 移动分享页里的内部 room_id（19 位），不能当房间号用 */
    private val reflowIdRe = Regex("""reflow/(\d{10,25})""", RegexOption.IGNORE_CASE)
    private val roomIdParamRe = Regex("""[?&]room_id=(\d{10,25})""", RegexOption.IGNORE_CASE)

    /** 作品（视频/图文）分享页：不是直播间，单独提示 */
    private val videoShareRe =
        Regex("""(iesdouyin\.com/share/video|douyin\.com/video/|/share/slide)""", RegexOption.IGNORE_CASE)

    private val bareRidRe = Regex("""^\d{6,20}$""")

    /** 哔哩哔哩：bili:21452505 / live.bilibili.com/21452505 / live.bilibili.com/blanc/21452505 */
    private val biliPrefixRe = Regex("""^bili:(\d{3,12})$""", RegexOption.IGNORE_CASE)
    private val biliLiveRe =
        Regex("""live\.bilibili\.com/(?:[a-zA-Z]+/)?(\d{3,12})""", RegexOption.IGNORE_CASE)

    /** 哔哩哔哩短链 b23.tv/xxxx（分享出来的都是这个） */
    private val biliShortRe = Regex("""b23\.tv/([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)

    /** 哔哩哔哩页面 / 接口里的 room_id 字段 */
    private val biliRoomFieldRe = Regex("""room_?id["'\s:=]+(\d{3,12})""", RegexOption.IGNORE_CASE)

    /** 哔哩哔哩作品页（视频/专栏），不是直播间 */
    private val biliVideoRe = Regex("""bilibili\.com/(video|read|bangumi|cheese)/""", RegexOption.IGNORE_CASE)

    private const val TIP =
        "没认出直播间号。可以直接填纯数字房间号；也可以复制直播间链接（抖音 live.douyin.com/…、" +
            "哔哩哔哩 live.bilibili.com/… 或 b23.tv 短链）粘进来"

    /** 只要房间号，失败返回 null（老的调用方用这个） */
    suspend fun parse(raw: String): String? = when (val r = parseDetailed(raw)) {
        is Result.Ok -> r.rid
        is Result.Fail -> null
    }

    /**
     * 解析并带上失败原因，界面可以直接显示。
     *
     * [platform] 是用户在「新增」里没写链接、只填了一串纯数字时采用的平台；
     * 只要文本里出现了平台域名（douyin / bilibili / b23.tv），就以链接为准，忽略这个选择。
     */
    suspend fun parseDetailed(
        raw: String,
        platform: LivePlatform = LivePlatform.DOUYIN
    ): Result = withContext(Dispatchers.IO) {
        val text = raw.trim()
        if (text.isEmpty()) return@withContext Result.Fail("请先填直播间号，或者粘贴直播间链接、分享口令")

        // 0) 已经是编码好的房间号
        biliPrefixRe.find(text)?.let { return@withContext Result.Ok(RoomId.of(LivePlatform.BILIBILI, it.groupValues[1])) }

        // 1) 纯数字：按用户选的平台
        if (bareRidRe.matches(text)) return@withContext Result.Ok(RoomId.of(platform, text))

        // 2) 直接是 哔哩哔哩直播间链接（含 /blanc/ 这种无号直播）
        biliLiveRe.find(text)?.let {
            return@withContext Result.Ok(RoomId.of(LivePlatform.BILIBILI, it.groupValues[1]))
        }

        // 3) 口令里抠链接：优先挑抖音域名的，避免抓到别的 App 的链接
        val urls = urlRe.findAll(text).map { it.value.trimEnd('.', ',', '，', '。', ')', '）') }.toList()
        val douyinUrl = urls.firstOrNull { it.contains("douyin", true) }
        val biliUrl = urls.firstOrNull { it.contains("bilibili", true) || it.contains("b23.tv", true) }
        val url = douyinUrl ?: biliUrl ?: urls.firstOrNull()

        if (url == null) {
            // 没链接：可能是「看看这个 live.douyin.com/123456789」这类文字
            liveRidRe.find(text)?.let { return@withContext Result.Ok(it.groupValues[1]) }
            return@withContext Result.Fail(TIP)
        }

        // 4) 已经是抖音直播间链接
        liveRidRe.find(url)?.let { return@withContext Result.Ok(it.groupValues[1]) }

        // 5) 哔哩哔哩链接 / 短链
        if (biliUrl != null) return@withContext resolveBilibiliLink(biliUrl)

        // 6) 抖音短链 / 别的抖音链接：跟重定向，再从最终地址、页面、reflow 接口里找
        resolveLink(url)
    }

    /** b23.tv 短链、带参数的直播间链接：跟一次重定向再找 room_id */
    private fun resolveBilibiliLink(url: String): Result {
        biliLiveRe.find(url)?.let {
            return Result.Ok(RoomId.of(LivePlatform.BILIBILI, it.groupValues[1]))
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", BilibiliResolver.UA)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                biliLiveRe.find(finalUrl)?.let {
                    return Result.Ok(RoomId.of(LivePlatform.BILIBILI, it.groupValues[1]))
                }
                // 短链落在哔哩哔哩首页/作品页：不是直播间
                if (biliVideoRe.containsMatchIn(finalUrl)) {
                    return Result.Fail("这是哔哩哔哩视频/番剧的链接，不是直播间。请在直播间点「分享 → 复制链接」再粘贴")
                }

                val body = resp.body?.string().orEmpty()
                    .let { if (it.length > 256 * 1024) it.take(256 * 1024) else it }
                biliLiveRe.find(body)?.let {
                    return Result.Ok(RoomId.of(LivePlatform.BILIBILI, it.groupValues[1]))
                }
                // 分享页里房间号常写在脚本里的 "room_id":21452505
                biliRoomFieldRe.find(body)?.let {
                    return Result.Ok(RoomId.of(LivePlatform.BILIBILI, it.groupValues[1]))
                }
                Result.Fail(
                    "这个哔哩哔哩链接能打开，但没认出直播间号。" +
                        "可以直接填 live.bilibili.com/ 后面那串数字"
                )
            }
        } catch (e: Exception) {
            Result.Fail("链接打不开（${e.javaClass.simpleName}）。检查网络后重试，或直接填房间号")
        }
    }

    private fun resolveLink(url: String): Result {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DouyinResolver.UA)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                liveRidRe.find(finalUrl)?.let { return Result.Ok(it.groupValues[1]) }
                webRidFieldRe.find(finalUrl)?.let { return Result.Ok(it.groupValues[1]) }

                // 落到 H5 页时房间号常写在脚本里；只看前 256KB，避免整页拖下来
                val body = resp.body?.string().orEmpty()
                    .let { if (it.length > 256 * 1024) it.take(256 * 1024) else it }
                liveRidRe.find(body)?.let { return Result.Ok(it.groupValues[1]) }
                webRidFieldRe.find(body)?.let { return Result.Ok(it.groupValues[1]) }

                // 移动分享页：地址里只有内部 room_id，页面上没有 room_id → web_rid 的对照，
                // 只能再请求一次 reflow/info 拿真正的直播间号
                val roomId = reflowIdRe.find(finalUrl)?.groupValues?.get(1)
                    ?: roomIdParamRe.find(finalUrl)?.groupValues?.get(1)
                    ?: reflowIdRe.find(body)?.groupValues?.get(1)
                if (roomId != null) {
                    webRidOfRoom(roomId)?.let { return Result.Ok(it) }
                    return Result.Fail(
                        "这个分享链接能打开，但换不到直播间号（房间可能已关播或已删除）。" +
                            "可以在抖音进到直播间后，用浏览器打开一次，复制 live.douyin.com/ 后面那串数字"
                    )
                }

                if (videoShareRe.containsMatchIn(finalUrl)) {
                    return Result.Fail("这是抖音作品（视频/图文）的分享链接，不是直播间。请在直播间里点「分享 → 复制链接」再粘贴")
                }

                // 失效/残缺的短链会被抖音直接甩到首页（实测 302 → https://www.douyin.com/）
                val endUrl = resp.request.url
                if (endUrl.host.lowercase() == "www.douyin.com" && endUrl.encodedPath.length <= 1) {
                    return Result.Fail("短链跳到了抖音首页，说明这段链接已失效或者复制不完整。重新复制一次，或直接填数字房间号")
                }

                Result.Fail(TIP)
            }
        } catch (e: Exception) {
            Result.Fail(
                "链接打不开（${e.javaClass.simpleName}）。检查网络后重试，" +
                    "或直接把 live.douyin.com/ 后面那串数字填进来"
            )
        }
    }

    /**
     * 用移动分享页里的内部 room_id 换真正的直播间号 web_rid。
     * reflow/info 是游客态接口：room_id 有效时返回里带 `"web_rid":"971054279946"`，
     * 无效时只有 `{"status_code":10011}`，所以拿不到数字就当失败。
     */
    private fun webRidOfRoom(roomId: String): String? {
        val u = "https://webcast.amemv.com/webcast/room/reflow/info/" +
            "?type_id=0&live_id=1&version_code=99.99.99&app_id=1128&room_id=$roomId"
        val req = Request.Builder()
            .url(u)
            .header("User-Agent", DouyinResolver.UA)
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        return try {
            Http.client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                webRidFieldRe.find(body)?.groupValues?.get(1)
            }
        } catch (e: Exception) {
            null
        }
    }
}
