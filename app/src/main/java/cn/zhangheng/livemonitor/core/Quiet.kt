package cn.zhangheng.livemonitor.core

/**
 * 当语句用的 try/catch：关流、释放锁、发通知这类"失败就算了"的动作。
 *
 * 直接用 runCatching 当语句会触发 Kotlin 的 "Unused return value of 'runCatching'" 告警，
 * 所以这里封一个只吃 Unit 的版本，意图也更明确。
 */
inline fun quietly(block: () -> Unit) {
    try {
        block()
    } catch (_: Throwable) {
        // 清理动作失败不影响主流程
    }
}
