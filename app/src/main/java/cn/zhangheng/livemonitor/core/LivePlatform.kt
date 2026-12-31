package cn.zhangheng.livemonitor.core

/**
 * 支持的直播平台。
 *
 * 房间号统一用「平台前缀」编码，而不是给每个模块加一个 platform 字段：
 *  - 抖音：纯数字（`232551178364`）——旧数据、旧设置、旧归档目录、旧「最近监听」全都原样有效；
 *  - 哔哩哔哩：`bili:<room_id>`（`bili:21452505`），room_id 就是直播间地址里那串数字。
 *
 * 这样一来所有按 rid 存的 key（[Prefs] 里 `poll_$rid`、`nick_$rid`、最近监听、`watching_rids`）
 * 天然按平台隔离，不会出现「抖音 12345」和「哔哩哔哩 12345」互相覆盖；
 * 归档目录、日志前缀、通知文案也都能从 rid 反推出平台。
 */
enum class LivePlatform(
    /** 界面上的平台标签（用官方名，不写简称） */
    val label: String,
    /** 归档目录名：<root>/抖音/… 、<root>/哔哩哔哩/… */
    val dirName: String,
    /** 文件名里的平台词：【主播】抖音直播录制… */
    val fileWord: String
) {
    DOUYIN("抖音", "抖音", "抖音"),
    BILIBILI("哔哩哔哩", "哔哩哔哩", "哔哩哔哩");

    companion object {
        /** 解析用户选的平台名（设置/对话框里传过来的），认不出按抖音；旧值「B站」仍认 */
        fun of(value: String?): LivePlatform = when (value?.trim()?.uppercase()) {
            "BILIBILI", "BILI", "哔哩哔哩", "B站" -> BILIBILI
            else -> DOUYIN
        }
    }
}

/** 房间号的编解码：`bili:21452505` ⇄ (BILIBILI, 21452505) */
object RoomId {

    const val BILI_PREFIX = "bili:"

    fun of(platform: LivePlatform, raw: String): String {
        val id = raw.trim()
        return if (platform == LivePlatform.BILIBILI) {
            if (id.startsWith(BILI_PREFIX, true)) id else BILI_PREFIX + id
        } else {
            id.removePrefix(BILI_PREFIX)
        }
    }

    fun platform(rid: String): LivePlatform =
        if (rid.startsWith(BILI_PREFIX, ignoreCase = true)) LivePlatform.BILIBILI else LivePlatform.DOUYIN

    /** 纯房间号（接口参数、进直播间、界面显示都用它） */
    fun raw(rid: String): String =
        if (rid.startsWith(BILI_PREFIX, ignoreCase = true)) rid.substring(BILI_PREFIX.length) else rid

    /** 给人看的「平台 + 房间号」，通知、告警、上报里统一用它，别把 `bili:` 露出去 */
    fun display(rid: String): String =
        if (rid.isBlank()) "" else "${platform(rid).label} ${raw(rid)}"
}
