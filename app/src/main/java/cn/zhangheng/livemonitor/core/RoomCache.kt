package cn.zhangheng.livemonitor.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import cn.zhangheng.livemonitor.App
import java.io.File

/**
 * 主播头像缓存：只给界面用，不进归档。
 * 缓存一份到 cacheDir，下次开监听/开录制时先显示头像，接口回来后再覆盖成最新的。
 */
object RoomCache {

    private fun avatarFile(rid: String): File = File(App.ctx().cacheDir, "room_avatar_$rid.jpg")

    fun avatar(rid: String): Bitmap? {
        if (rid.isBlank()) return null
        val f = avatarFile(rid)
        if (!f.isFile || f.length() < 100) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }

    fun saveAvatar(rid: String, bytes: ByteArray) {
        if (rid.isBlank() || bytes.isEmpty()) return
        val ok = runCatching { avatarFile(rid).writeBytes(bytes) }.isSuccess
        if (!ok) AppState.log("头像缓存写入失败，下次仍需联网取图")
    }

    /**
     * 把缓存的主播名 / 头像铺到界面对应的房间上。
     * 冷启动、开始监听、开始录制时都调一次：先有内容，接口回来后再覆盖成最新的。
     * 用缓存直接覆盖（不是"空才填"），换房间时不会残留上一个主播的名字。
     *
     * 标题不铺：标题属于「这一场直播」的信息，停止监听后已经清空，
     * 冷启动又填回来的话，卡片会显示上一场的直播标题，看着像还在播。
     */
    fun restoreIntoRoom(rid: String) {
        if (rid.isBlank()) return
        SessionHub.ensure(rid)
        SessionHub.patch(rid) {
            it.copy(nick = Prefs.cachedNick(rid), avatar = avatar(rid))
        }
    }
}
