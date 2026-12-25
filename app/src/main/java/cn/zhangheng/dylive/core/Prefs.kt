package cn.zhangheng.dylive.core

import android.content.Context
import cn.zhangheng.dylive.App
import java.io.File

object Prefs {

    private val sp by lazy { App.ctx().getSharedPreferences("dylive", Context.MODE_PRIVATE) }

    /** 抖音直播间号，即 live.douyin.com/ 后面那串数字 */
    var webRid: String
        get() = sp.getString("web_rid", "") ?: ""
        set(v) = sp.edit().putString("web_rid", v.trim()).apply()

    /** 未开播时的轮询间隔（秒） */
    var pollSec: Int
        get() = sp.getInt("poll_sec", 120)
        set(v) = sp.edit().putInt("poll_sec", v).apply()

    /** 录制中短暂等待（秒） */
    var idleSec: Int
        get() = sp.getInt("idle_sec", 30)
        set(v) = sp.edit().putInt("idle_sec", v).apply()

    fun pollDelay(): Long = pollSec * 1000L

    fun idleDelay(): Long = idleSec * 1000L

    /** Android/data/<pkg>/files —— 免存储权限，可长期写大文件 */
    fun recordRoot(): File = App.ctx().getExternalFilesDir(null) ?: App.ctx().filesDir
}
