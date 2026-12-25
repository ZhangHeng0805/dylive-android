package cn.zhangheng.dylive.resolve

import cn.zhangheng.dylive.core.Http
import cn.zhangheng.dylive.core.quietly
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

data class StreamOption(val quality: String, val url: String, val isHls: Boolean)

data class ResolveResult(
    val living: Boolean,
    val nickName: String = "",
    val title: String = "",
    /** 当前在线：优先取 stats.user_count_str（具体人数，如「263」），退回房间级的「400+」 */
    val userCount: String = "",
    /** 总观看（累计看过），接口给的就是「32.3万」这种展示值，原样透传 */
    val totalUser: String = "",
    /** 点赞数，原始数字；界面按 PC 端 formatNumber 的口径格式化 */
    val likeCount: Long = 0L,
    val streams: List<StreamOption> = emptyList(),
    val error: String? = null,
    /** true = 网络/接口类失败，值得退避重试；false = 确定未开播或房间号有误，重试没意义 */
    val retryable: Boolean = false,
    /** 直播间封面图，PC 端会存成「…封面.jpg」 */
    val coverUrl: String = "",
    /** 主播头像，UI 上那个圆形头像 */
    val avatarUrl: String = ""
)

/**
 * 抖音直播解析（纯 HTTP 路线，A 路）。
 *
 * 思路与桌面端一致：先拿 web 端 cookie（ttwid），再请求 room/web/enter 接口，
 * 从 stream_url.flv_pull_url 里按档位挑最高画质。
 * 若被风控拦截，会返回带 HTTP 码 / status_code 的 error，UI 上直接可见，
 * 此时改用 WebFallbackActivity（B 路）抓地址。
 */
object DouyinResolver {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val REFERER = "https://live.douyin.com/"

    /** 抖音 web 端的档位键，越靠前画质越高 */
    private val qualityOrder = listOf("FULL_HD1", "HD1", "SD1", "SD2", "LD1", "LD2", "ORIGIN")

    @Volatile
    private var warmed = false

    suspend fun resolve(webRid: String): ResolveResult = withContext(Dispatchers.IO) {
        warmCookie()

        val url = buildString {
            append("https://live.douyin.com/webcast/room/web/enter/?aid=6383&app_name=douyin_web&live_id=1")
            append("&device_platform=web&language=zh-CN&enter_from=web_live&cookie_enabled=true")
            append("&screen_width=1920&screen_height=1080&browser_language=zh-CN&browser_platform=Win32")
            append("&browser_name=Chrome&browser_version=131.0.0.0")
            append("&web_rid=").append(webRid)
        }

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "https://live.douyin.com/$webRid")
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()

        var result: ResolveResult? = null
        try {
            Http.client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                result = if (resp.isSuccessful) {
                    parse(body)
                } else {
                    ResolveResult(
                        living = false,
                        error = "HTTP ${resp.code}：${body.take(150)}",
                        retryable = true
                    )
                }
            }
        } catch (e: Exception) {
            result = ResolveResult(
                living = false,
                error = "${e.javaClass.simpleName}: ${e.message}",
                retryable = true
            )
        }
        result ?: ResolveResult(living = false, error = "空响应", retryable = true)
    }

    private fun warmCookie() {
        if (warmed) return
        quietly {
            val req = Request.Builder()
                .url("https://live.douyin.com/")
                .header("User-Agent", UA)
                .get()
                .build()
            Http.client.newCall(req).execute().use { it.close() }
            warmed = true
        }
    }

    private fun parse(body: String): ResolveResult {
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return ResolveResult(false, error = "非 JSON 响应：${body.take(120)}")

        val statusCode = root.optInt("status_code", -1)
        val data = root.optJSONObject("data")
            ?: return ResolveResult(
                false,
                error = "status_code=$statusCode，无 data（多半被风控/签名拦截）",
                retryable = true
            )

        val arr = data.optJSONArray("data")
        if (arr == null || arr.length() == 0) {
            return ResolveResult(false, error = "status_code=$statusCode，房间无数据（房间号是否写错？）")
        }

        val room = arr.optJSONObject(0) ?: return ResolveResult(false, error = "房间字段缺失")
        val status = room.optInt("status", 0)
        val title = room.optString("title", "")
        // 在播时主播信息在 room.owner；未开播时 room 里没有 owner，主播信息挪到了 data.user
        val user = data.optJSONObject("user")
        val owner = room.optJSONObject("owner") ?: user
        val nick = owner?.optString("nickname", "").orEmpty()
            .ifBlank { user?.optString("nickname", "").orEmpty() }
        // 统计口径与 PC 端 DouYinDataService 一致：
        // 在线 = stats.user_count_str（具体人数；房间级 user_count_str 是「400+」这种模糊值，只做兜底）
        // 总观看 = stats.total_user_str，点赞 = room.like_count
        val stats = room.optJSONObject("stats")
        val users = stats?.optString("user_count_str", "").orEmpty()
            .ifBlank { room.optString("user_count_str", "") }
        val totalUser = stats?.optString("total_user_str", "").orEmpty()
        val likes = room.optLong("like_count", 0L)
        // 封面：cover.url_list[0]，取不到就空着（不影响录制）
        val cover = room.optJSONObject("cover")?.optJSONArray("url_list")?.optString(0).orEmpty()
        val avatar = avatarOf(owner) ?: avatarOf(user).orEmpty()

        if (status != 2) {
            // 未开播也带上封面/头像，面板上照样显示主播样子
            return ResolveResult(
                false,
                nickName = nick,
                title = title,
                error = "未开播（status=$status）",
                coverUrl = cover,
                avatarUrl = avatar
            )
        }

        val streams = mutableListOf<StreamOption>()
        val su = room.optJSONObject("stream_url")

        su?.optJSONObject("flv_pull_url")?.let { m ->
            val keys = m.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val u = m.optString(k, "")
                if (u.isNotEmpty()) streams += StreamOption(k, u, isHls = false)
            }
        }
        su?.optJSONObject("hls_pull_url_map")?.let { m ->
            val keys = m.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val u = m.optString(k, "")
                if (u.isNotEmpty()) streams += StreamOption(k, u, isHls = true)
            }
        }

        if (streams.isEmpty()) {
            return ResolveResult(
                false,
                nickName = nick,
                title = title,
                error = "已开播但无流地址（可能需登录态）",
                retryable = true
            )
        }

        val sorted = streams.sortedWith(
            compareBy({ if (it.isHls) 1 else 0 }, { rank(it.quality) })
        )
        return ResolveResult(
            living = true,
            nickName = nick,
            title = title,
            userCount = users,
            totalUser = totalUser,
            likeCount = likes,
            streams = sorted,
            coverUrl = cover,
            avatarUrl = avatar
        )
    }

    private fun rank(q: String): Int = qualityOrder.indexOf(q).let { if (it < 0) 90 else it }

    /** 头像在 avatar_thumb.url_list[0]，owner / user 两处结构一致 */
    private fun avatarOf(o: JSONObject?): String? = o
        ?.optJSONObject("avatar_thumb")
        ?.optJSONArray("url_list")
        ?.optString(0)
        ?.takeIf { it.isNotBlank() }
}
