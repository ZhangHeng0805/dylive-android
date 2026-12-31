package cn.zhangheng.livemonitor.core

import cn.zhangheng.livemonitor.resolve.StreamOption

/**
 * 录制画质档位：在「清晰度从高到低」排好的流里取第几档，与 PC 端 RecordQuality 同口径。
 *
 * 接口每轮返回的档位数量和名字都会变（原画/蓝光/超清…），所以不能认死某个 key，
 * 只能按「第几档」取：最高=第一档，最低=最后一档，中等=中间档（偶数档偏下）。
 */
enum class RecQuality(val key: String, val label: String) {
    HIGH("HIGH", "最高"),
    MIDDLE("MIDDLE", "中等"),
    LOW("LOW", "最低");

    /** 在 size 个档位里取下标，与 PC 端 RecordQuality.indexOf(size) 完全一致 */
    fun indexOf(size: Int): Int {
        if (size <= 1) return 0
        return when (this) {
            LOW -> size - 1
            MIDDLE -> minOf(size - 1, size / 2)
            HIGH -> 0
        }
    }

    companion object {
        /** 兼容枚举名（HIGH/MIDDLE/LOW）和中文标签（最高/中等/最低），认不出按「最高」，别因为配置写错录不了 */
        fun of(value: String?): RecQuality = when (value?.trim()?.uppercase()) {
            "MIDDLE", "中等", "MEDIUM" -> MIDDLE
            "LOW", "最低", "MIN" -> LOW
            else -> HIGH
        }
    }
}

/**
 * 按录制画质档位从已排序（高→低）的流里挑一路，对应 PC 端 Room.getSelectedStream()。
 * 档位数比预期少时退回第一档，不至于取不到流。
 */
fun List<StreamOption>.pickBy(quality: String = Prefs.recQuality): StreamOption? =
    getOrNull(RecQuality.of(quality).indexOf(size))

/**
 * 录制取流：只在 flv 里按档位挑。
 *
 * 接口给的 streams 是「flv 在前、hls 在后」的混合列表，hls 那条是 m3u8 播放列表（几百字节文本），
 * 直接当 flv 写就是 0MB 秒断。所以录制的档位索引必须只算 flv 那几路，
 * 与 PC 端一致（PC 的 Room.streams 只解析 flv_pull_url）。
 */
fun List<StreamOption>.pickFlvBy(quality: String = Prefs.recQuality): StreamOption? {
    val flv = filter { !it.isHls }
    if (flv.isEmpty()) return null
    return flv[RecQuality.of(quality).indexOf(flv.size)]
}
