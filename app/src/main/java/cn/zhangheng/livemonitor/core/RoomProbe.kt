package cn.zhangheng.livemonitor.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import cn.zhangheng.livemonitor.resolve.Resolvers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * 没开监听时卡片上的「刷新」走这里。
 *
 * 只拉一次房间数据，把昵称 / 头像 / 封面刷成最新的，然后记下刷新时间；
 * 不进入监听轮询，也不动「是否在播 / 在线人数」这些本场状态——
 * 那些是监听才有的口径，没监听却说「直播中」会误导。
 */
object RoomProbe {

    /** 返回是否刷新成功（网络/接口失败返回 false，界面提示一下就行） */
    suspend fun once(rid: String): Boolean = withContext(Dispatchers.IO) {
        if (rid.isBlank()) return@withContext false
        var ok = false
        quietly {
            val r = Resolvers.resolve(rid)
            SessionHub.ensure(rid)
            if (r.nickName.isNotBlank()) {
                SessionHub.patch(rid) { it.copy(nick = r.nickName) }
                Prefs.saveRoomInfo(rid, r.nickName, r.title.ifBlank { Prefs.cachedTitle(rid) })
                syncRecentNick(rid, r.nickName)
            }
            if (r.avatarUrl.isNotBlank()) {
                fetchBitmap(r.avatarUrl, rid)?.let { bmp -> SessionHub.patch(rid) { it.copy(avatar = bmp) } }
            }
            if (r.coverUrl.isNotBlank()) {
                fetchBitmap(r.coverUrl, rid)?.let { bmp -> SessionHub.patch(rid) { it.copy(cover = bmp) } }
            }
            ok = true
        }
        SessionHub.patch(rid) { it.copy(lastRefreshAt = System.currentTimeMillis()) }
        ok
    }

    /** 和监听服务里一样：把「最近监听」这条记录的昵称补成真名 */
    private fun syncRecentNick(rid: String, nick: String) {
        if (nick.isBlank()) return
        if (Prefs.recentRooms().firstOrNull { it.rid == rid }?.nick != nick) {
            Prefs.pushRecent(rid, nick)
        }
    }

    private fun fetchBitmap(url: String, rid: String): Bitmap? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Resolvers.UA)
            .header("Referer", Resolvers.referer(rid))
            .build()
        Http.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val bytes = resp.body?.bytes() ?: return@use null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    }.getOrNull()
}
