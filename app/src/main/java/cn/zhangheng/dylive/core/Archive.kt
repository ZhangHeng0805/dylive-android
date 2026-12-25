package cn.zhangheng.dylive.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录像归档，目录与命名和 PC 端（星曦向荣直播监听）保持一致，方便两边文件直接拷到一起：
 *
 * ```
 * <root>/抖音/<主播名>[<房间号>]/<yyyy-MM-dd>/
 *     【主播名】抖音直播录制yyyy-MM-dd HH-mm-ss[标题].flv → .mp4
 *     【主播名】抖音直播录制yyyy-MM-dd HH-mm-ss[标题]-part2.flv → .mp4
 *     yyyy-MM-dd HH-mm-ss监听.log
 *     yyyy-MM-dd HH-mm-ss封面.jpg
 * ```
 */
object Archive {

    /** 与 PC 端 Constant.Application 同名，导出的文件夹能直接合并 */
    const val APP_DIR = "【星曦向荣】直播监听工具"
    const val PLATFORM = "抖音"

    private const val UNKNOWN_NICK = "未知主播"

    fun root(): File = File(Prefs.recordRoot(), APP_DIR)

    fun dateDir(at: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(at))

    fun fileTime(at: Long): String = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.CHINA).format(Date(at))

    /** 日志行时间戳，PC 端是 `yyyy-MM-dd HH:mm:ss : 内容` */
    fun logTime(at: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(at))

    /** 主播名/标题里的非法字符换成下划线，和 PC 的 FileUtil.filterFileName 一个思路 */
    fun sanitize(raw: String, maxLen: Int = 60): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_").trim()
        if (cleaned.isEmpty()) return "无"
        return if (cleaned.length > maxLen) cleaned.substring(0, maxLen) else cleaned
    }

    /** <root>/抖音/<主播名>[<房间号>]/<yyyy-MM-dd> */
    fun sessionDir(nickName: String, webRid: String, at: Long): File {
        val nick = sanitize(nickName.ifBlank { UNKNOWN_NICK }, 40)
        val rid = sanitize(webRid, 30)
        return File(File(File(root(), PLATFORM), "$nick[$rid]"), dateDir(at))
    }

    /** 【主播名】抖音直播录制yyyy-MM-dd HH-mm-ss[标题] */
    fun baseName(nickName: String, title: String, at: Long): String {
        val nick = sanitize(nickName.ifBlank { UNKNOWN_NICK }, 40)
        val t = sanitize(title, 40)
        return "【$nick】${PLATFORM}直播录制${fileTime(at)}[$t]"
    }

    fun segmentFile(dir: File, base: String, index: Int): File =
        if (index <= 1) File(dir, "$base.flv") else File(dir, "$base-part$index.flv")

    fun logFile(dir: File, base: String): File = File(dir, "$base" + "监听.log")

    fun coverFile(dir: File, base: String): File = File(dir, "$base" + "封面.jpg")
}
