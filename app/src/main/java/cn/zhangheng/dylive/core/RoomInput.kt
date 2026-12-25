package cn.zhangheng.dylive.core

import cn.zhangheng.dylive.resolve.DouyinResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * 「新增直播监听」的输入解析：不管用户粘的是什么，最后都要落到抖音的 web_rid（一串数字）。
 *
 * 支持四种写法：
 *  1. 纯房间号：232551178364
 *  2. 直播间链接：https://live.douyin.com/232551178364（带查询参数也行）
 *  3. 分享短链：https://v.douyin.com/xxxxxx/ —— 跟一次 302，从最终地址里取房间号
 *  4. App 分享口令（一整段中文夹着短链）：「7- #直播 某某的直播间 https://v.douyin.com/xxx …」
 */
object RoomInput {

    private val urlRe = Regex("""https?://[^\s"'<>，。、；！？）】」【《》]+""", RegexOption.IGNORE_CASE)

    /** live.douyin.com/123456789 —— 唯一可信的房间号来源 */
    private val liveRidRe = Regex("""live\.douyin\.com/(\d{6,20})""", RegexOption.IGNORE_CASE)

    /** 页面/接口里偶尔会直接带 web_rid 字段 */
    private val webRidFieldRe = Regex("""web_?rid["'\s:=]+(\d{6,20})""", RegexOption.IGNORE_CASE)

    private val bareRidRe = Regex("""^\d{6,20}$""")

    /** 返回解析出的房间号；认不出来返回 null（由界面提示用户换一种写法） */
    suspend fun parse(raw: String): String? = withContext(Dispatchers.IO) {
        val text = raw.trim()
        if (text.isEmpty()) return@withContext null

        // 1) 纯数字
        if (bareRidRe.matches(text)) return@withContext text

        // 2) 口令里抠链接：优先挑抖音域名的，避免抓到别的 App 的链接
        val urls = urlRe.findAll(text).map { it.value.trimEnd('.', ',', '，', '。', ')', '）') }.toList()
        val url = urls.firstOrNull { it.contains("douyin", true) } ?: urls.firstOrNull()

        if (url == null) {
            // 没链接：可能是「看看这个 live.douyin.com/123456789」这类文字
            liveRidRe.find(text)?.let { return@withContext it.groupValues[1] }
            return@withContext null
        }

        // 3) 已经是直播间链接
        liveRidRe.find(url)?.let { return@withContext it.groupValues[1] }

        // 4) 短链 / 别的抖音链接：跟一次重定向，再从最终地址或页面里找
        resolveLink(url)
    }

    private fun resolveLink(url: String): String? {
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
                liveRidRe.find(finalUrl)?.let { return it.groupValues[1] }
                webRidFieldRe.find(finalUrl)?.let { return it.groupValues[1] }
                // 落到 H5 详情页时，房间号常常写在页面脚本里；只看前 256KB，避免整页拖下来
                val body = (resp.body?.string().orEmpty()).take(256 * 1024)
                liveRidRe.find(body)?.let { return it.groupValues[1] }
                webRidFieldRe.find(body)?.let { return it.groupValues[1] }
                null
            }
        } catch (e: Exception) {
            null
        }
    }
}
