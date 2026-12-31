package cn.zhangheng.livemonitor.core

import android.os.Build
import android.os.Environment
import cn.zhangheng.livemonitor.App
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
 *     截图/【主播名】抖音直播截帧yyyy-MM-dd HH-mm-ss.jpg
 * ```
 */
object Archive {

    /** 与 PC 端 Constant.Application 同名，导出的文件夹能直接合并 */
    const val APP_DIR = "【星曦向荣】直播监听工具"
    const val PLATFORM = "抖音"

    /** 截图子目录：<日期>/截图/ —— 纯享播放的截帧单独放这儿，不和录像、封面、日志混在一起 */
    const val SHOT_DIR = "截图"

    private const val UNKNOWN_NICK = "未知主播"

    /**
     * 公共目录放录像：直接落在系统「下载 / Download」下，文件管理器、数据线都能直接看到。
     * Android 11 起要「所有文件访问」权限（MANAGE_EXTERNAL_STORAGE）；
     * 没授权时退回应用专属目录，保证照样能录，不因为权限问题丢场。
     */
    fun hasAllFiles(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /** /storage/emulated/0/Download/【星曦向荣】直播监听工具 */
    @Suppress("DEPRECATION") // 公共下载目录只能这样取，新 API 必须过 MediaStore，写大文件反而更绕
    fun publicRoot(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        APP_DIR
    )

    fun privateRoot(): File =
        File(App.ctx().getExternalFilesDir(null) ?: App.ctx().filesDir, APP_DIR)

    fun root(): File = if (hasAllFiles()) publicRoot() else privateRoot()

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

    /** <root>/<平台>/<主播名>[<房间号>] —— 一个主播一个目录，下面是各天的录制 */
    fun roomDir(nickName: String, rid: String): File {
        val nick = sanitize(nickName.ifBlank { UNKNOWN_NICK }, 40)
        val id = sanitize(RoomId.raw(rid), 30)
        return File(File(root(), RoomId.platform(rid).dirName), "$nick[$id]")
    }

    /** <root>/<平台>/<主播名>[<房间号>]/<yyyy-MM-dd> */
    fun sessionDir(nickName: String, rid: String, at: Long): File =
        File(roomDir(nickName, rid), dateDir(at))

    /** 【主播名】抖音直播录制yyyy-MM-dd HH-mm-ss[标题] */
    fun baseName(nickName: String, title: String, at: Long, rid: String): String {
        val nick = sanitize(nickName.ifBlank { UNKNOWN_NICK }, 40)
        val t = sanitize(title, 40)
        return "【$nick】${RoomId.platform(rid).fileWord}直播录制${fileTime(at)}[$t]"
    }

    /** 【主播名】抖音直播截帧yyyy-MM-dd HH-mm-ss（纯享播放截帧；扩展名由调用方加） */
    fun shotName(nickName: String, rid: String, at: Long): String {
        val nick = sanitize(nickName.ifBlank { UNKNOWN_NICK }, 40)
        return "【$nick】${RoomId.platform(rid).fileWord}直播截帧${fileTime(at)}"
    }

    fun segmentFile(dir: File, base: String, index: Int): File =
        if (index <= 1) File(dir, "$base.flv") else File(dir, "$base-part$index.flv")

    fun logFile(dir: File, base: String): File = File(dir, "$base" + "监听.log")

    fun coverFile(dir: File, base: String): File = File(dir, "$base" + "封面.jpg")

    // ------------------------------------------------------------ 用系统文件管理器打开

    private const val EXTERNAL_STORAGE_PROVIDER = "com.android.externalstorage.documents"
    private const val MIME_DIR = "vnd.android.document/directory"

    /**
     * 打开某个目录到系统文件管理器。
     *
     * 第三方 App 直接 VIEW `content://.../document/...` 会被 SecurityException 拦掉，
     * 必须先用 SAF（ACTION_OPEN_DOCUMENT_TREE）拿到 Download 的持久授权；有授权后才能拼出
     * 子目录的 document uri 直达。没授权（tree=null）直接返回 false，由调用方走内置目录页。
     */
    fun openInFileManager(ctx: android.content.Context, tree: android.net.Uri?, dir: File): Boolean {
        if (tree == null) return false
        val abs = dir.absolutePath
        val treeDocId = runCatching {
            android.provider.DocumentsContract.getTreeDocumentId(tree)
        }.getOrNull() ?: return false
        val base = docIdToPath(treeDocId) ?: return false
        if (abs != base && !abs.startsWith("$base/")) return false

        val rel = abs.removePrefix(base).trimStart('/')
        val docId = if (rel.isEmpty()) treeDocId else "$treeDocId/$rel"
        val sub = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        if (tryView(ctx, sub)) return true
        // 子目录打不开就退到授权的根目录，用户自己再点进去
        val root = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId)
        return tryView(ctx, root)
    }

    private fun tryView(ctx: android.content.Context, uri: android.net.Uri): Boolean {
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(uri, MIME_DIR)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return runCatching { ctx.startActivity(intent) }.isSuccess
    }

    /** SAF 的 documentId 形如 `primary:Download/xx`，转回真实路径 */
    private fun docIdToPath(docId: String): String? {
        val prefix = "primary:"
        if (!docId.startsWith(prefix)) return null
        val rest = docId.removePrefix(prefix).trim('/')
        val root = Environment.getExternalStorageDirectory().absolutePath
        return if (rest.isEmpty()) root else "$root/$rest"
    }
}
