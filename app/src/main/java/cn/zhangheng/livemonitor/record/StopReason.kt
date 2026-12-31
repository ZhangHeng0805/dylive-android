package cn.zhangheng.livemonitor.record

/** 一段录制为什么结束，决定下一步是重连还是收场。 */
enum class StopReason {
    /** 到达分段大小/时长上限，正常切段 */
    SEGMENT_FULL,

    /** 网络/断流，需要重新取地址再续录 */
    NETWORK_ERROR,

    /** 检测到录制画质档位变了，正常收尾换档重录（不是断流，不算失败、不退避） */
    QUALITY_SWITCH,

    /** 用户点了停止 */
    STOPPED
}
