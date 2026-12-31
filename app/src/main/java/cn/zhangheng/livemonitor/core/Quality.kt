package cn.zhangheng.livemonitor.core

/**
 * 抖音的档位代码 → 面板上显示的中文名。
 * 与 PC 端「直播监听面板」的叫法对齐（PC 的录制状态条写的是「蓝光」这种中文）。
 */
object Quality {

    fun zh(code: String): String = when (code.trim().uppercase()) {
        "", "-" -> "-"
        "ORIGIN", "ORIGINAL" -> "原画"
        "FULL_HD1", "FULL_HD" -> "蓝光"
        "HD1", "HD" -> "超清"
        "SD1" -> "高清"
        "SD2" -> "标清"
        "LD1", "LD2" -> "流畅"
        "MANUAL" -> "兜底"
        else -> code
    }
}
