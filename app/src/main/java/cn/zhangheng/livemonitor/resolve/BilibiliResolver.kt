package cn.zhangheng.livemonitor.resolve

import cn.zhangheng.livemonitor.core.Http
import cn.zhangheng.livemonitor.core.LivePlatform
import cn.zhangheng.livemonitor.core.RiskControl
import cn.zhangheng.livemonitor.core.RoomId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale

/**
 * 哔哩哔哩直播解析。
 *
 * 走的是**免签名**的老接口（游客态纯 HTTP，不需要 wbi / buvid3）：
 *  1. `room/v1/Room/get_info?room_id=` —— 开播状态、标题、封面、人气
 *  2. `live_user/v1/UserInfo/get_anchor_in_room?roomid=` —— 主播昵称 + 头像
 *  3. `room/v1/Room/playUrl?cid=&platform=web&qn=10000` —— 直播流地址（`data.durl[0].url`）
 *
 * 两点实测结论（2026-12）：
 *  - `xlive/web-room/...` 那套新接口一律 `code=-352`（缺 wbi 签名），所以只用 v1 老接口；
 *  - 游客态只给一档「高清」（qn=150，`current_qn` 会说真话），请求 10000/400/250 都被降级成同一档，
 *    所以这里直接把服务端给的这一档当唯一档位，不假装有多档可选。
 *
 * 拉流（flv）必须带 `Referer: https://live.bilibili.com/<room_id>`，否则 CDN 给 403。
 */
object BilibiliResolver {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    fun referer(roomId: String): String = "https://live.bilibili.com/$roomId"

    fun pageUrl(roomId: String): String = "https://live.bilibili.com/$roomId"

    /** qn → 中文档位名（服务端给了 desc 就用 desc，这里只是兜底） */
    private val qnName = mapOf(
        10000 to "原画",
        400 to "蓝光",
        250 to "超清",
        150 to "高清",
        80 to "流畅"
    )

    suspend fun resolve(roomId: String): ResolveResult = withContext(Dispatchers.IO) {
        val info = fetchInfo(roomId)
            ?: return@withContext fail("哔哩哔哩接口请求失败", retryable = true)
        info.error?.let { return@withContext fail(it, info.retryable) }

        val anchor = fetchAnchor(roomId)
        val base = ResolveResult(
            living = false,
            nickName = anchor?.first.orEmpty(),
            title = info.title,
            coverUrl = info.cover,
            avatarUrl = anchor?.second.orEmpty()
        )

        if (!info.living) return@withContext base.copy(error = info.offlineWhy)

        val stream = fetchStream(roomId)
            ?: return@withContext base.copy(
                living = true,
                error = "已开播但没拿到流地址（可能只在手机端可见）",
                retryable = true
            )

        base.copy(
            living = true,
            userCount = fmt(info.online),
            totalUser = "",
            likeCount = 0L,
            streams = listOf(stream)
        )
    }

    private fun fail(msg: String, retryable: Boolean) =
        ResolveResult(living = false, error = msg, retryable = retryable)

    // ---------------------------------------------------------------- 房间信息

    private class RoomInfo(
        val living: Boolean,
        val offlineWhy: String,
        val title: String,
        val cover: String,
        val online: Long,
        val error: String? = null,
        val retryable: Boolean = false
    )

    private fun fetchInfo(roomId: String): RoomInfo? {
        val body = get("https://api.live.bilibili.com/room/v1/Room/get_info?room_id=$roomId", roomId)
            ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return RoomInfo(false, "", "", "", 0L, "非 JSON 响应：${body.take(120)}", true)

        val code = root.optInt("code", -1)
        if (code != 0) {
            // -352 / -412 是平台风控；其余（-400 之类）说明房间号有问题，重试没意义
            val risk = code == -352 || code == -412
            if (risk) {
                RiskControl.record(
                    RoomId.of(LivePlatform.BILIBILI, roomId),
                    RiskControl.Kind.HTTP_BLOCKED,
                    "哔哩哔哩接口 code=$code"
                )
            }
            return RoomInfo(
                false, "", "", "", 0L,
                if (risk) "被哔哩哔哩风控（code=$code），稍后会自动重试"
                else "哔哩哔哩接口 code=$code（房间号是否写错？）",
                retryable = risk
            )
        }

        val d = root.optJSONObject("data")
            ?: return RoomInfo(false, "", "", "", 0L, "哔哩哔哩接口无 data", true)

        val status = d.optInt("live_status", 0)
        val title = d.optString("title", "")
        val cover = d.optString("user_cover", "")
            .ifBlank { d.optString("cover", "") }
            .ifBlank { d.optString("keyframe", "") }
        val online = d.optLong("online", 0L)
        // live_status：0 未开播、1 直播中、2 轮播（轮播没有真实直播流，按未开播处理）
        val why = if (status == 2) "轮播中（没有直播流）" else "未开播（live_status=$status）"
        return RoomInfo(status == 1, why, title, cover, online)
    }

    /** 主播昵称 + 头像；拿不到就当空，不影响监听 */
    private fun fetchAnchor(roomId: String): Pair<String, String>? {
        val body = get(
            "https://api.live.bilibili.com/live_user/v1/UserInfo/get_anchor_in_room?roomid=$roomId",
            roomId
        ) ?: return null
        val info = runCatching {
            JSONObject(body).optJSONObject("data")?.optJSONObject("info")
        }.getOrNull() ?: return null
        val nick = info.optString("uname", "")
        val face = info.optString("face", "")
        if (nick.isBlank() && face.isBlank()) return null
        return nick to face
    }

    // ---------------------------------------------------------------- 流地址

    private fun fetchStream(roomId: String): StreamOption? {
        val body = get(
            "https://api.live.bilibili.com/room/v1/Room/playUrl?cid=$roomId&platform=web&qn=10000",
            roomId
        ) ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val d = root.optJSONObject("data") ?: return null
        val url = d.optJSONArray("durl")?.optJSONObject(0)?.optString("url", "").orEmpty()
        if (url.isBlank()) return null

        // 服务端会说「实际给的是哪一档」：以 current_qn 为准，别按我们请求的 10000 写
        val curQn = d.optInt("current_qn", 0)
        val desc = d.optJSONArray("quality_description")?.let { arr ->
            (0 until arr.length())
                .mapNotNull { arr.optJSONObject(it) }
                .firstOrNull { it.optInt("qn", -1) == curQn }
                ?.optString("desc", "")
                ?.takeIf { it.isNotBlank() }
        }
        val quality = desc ?: qnName[curQn] ?: "原画"
        return StreamOption(quality, url, isHls = url.contains(".m3u8", true))
    }

    // ---------------------------------------------------------------- 工具

    private fun get(url: String, roomId: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", referer(roomId))
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.string()
        }
    }.getOrNull()

    /** 人气值：和 PC 端口径一致折成「1.7万」「1761万」，别在卡片上摆 17608950 这种九位数 */
    private fun fmt(n: Long): String = when {
        n <= 0 -> "-"
        n < 10_000 -> n.toString()
        n < 100_000_000 -> {
            val w = n / 10_000.0
            if (w >= 100) "${w.toInt()}万" else String.format(Locale.CHINA, "%.1f万", w)
        }
        else -> String.format(Locale.CHINA, "%.1f亿", n / 100_000_000.0)
    }
}
