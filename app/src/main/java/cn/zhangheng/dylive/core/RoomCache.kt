package cn.zhangheng.dylive.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import cn.zhangheng.dylive.App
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
     * 把缓存的主播名/标题/头像铺到界面上。
     * 冷启动、开始监听、开始录制时都调一次：先有内容，接口回来后再覆盖成最新的。
     * 用缓存直接覆盖（不是"空才填"），换房间时不会残留上一个主播的名字。
     */
    fun restoreIntoState(rid: String) {
        if (rid.isBlank()) return
        val nick = Prefs.cachedNick(rid)
        if (nick.isNotBlank()) AppState.nickName.value = nick
        val title = Prefs.cachedTitle(rid)
        if (title.isNotBlank()) AppState.title.value = title
        avatar(rid)?.let { AppState.avatar.value = it }
    }
}
