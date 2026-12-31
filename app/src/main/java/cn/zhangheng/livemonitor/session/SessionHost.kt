package cn.zhangheng.livemonitor.session

import cn.zhangheng.livemonitor.health.HealthLevel
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * 会话的宿主：会话只管自己这个房间，凡是跨房间的东西（协程作用域、唤醒广播、通知、封片队列、
 * 开播提醒、健康告警通知）都交给宿主做。
 *
 * 现在的宿主是 [cn.zhangheng.livemonitor.service.MonitorService]，一个前台服务托管所有会话。
 */
interface SessionHost {

    /** 服务级的协程作用域，服务销毁时一起取消 */
    val scope: CoroutineScope

    /** 网络刚恢复：所有会话的等待都提前结束，马上重试 */
    fun netEpoch(): Long

    /** 即时指令（点了开始录制等）：所有会话立刻重跑一轮 */
    fun wakeEpoch(): Long
    fun wakeAll()

    /** 会话状态变了：宿主刷新常驻通知 */
    fun onStateChanged()

    /** 开播 / 下播：宿主发提醒（弹窗 + 铃声 + 震动） */
    fun onEvent(live: Boolean, rid: String)

    /** 「循环监听」关着时本场播完就收工，会话自己结束，宿主决定要不要停服务 */
    fun onSessionFinished(rid: String)

    /** 交给全局单线程封片队列（多房间同时满段时不能一起抢 CPU） */
    fun seal(flv: File)

    /** 健康告警通知（警告 / 严重） */
    fun notifyHealth(level: HealthLevel, title: String, detail: String)

    /**
     * 还能不能再起一路录制：同时录制路数有上限（设置页隐藏区），
     * [rid] 已经在录时不算占新名额，方便会话在同一房间上判断。
     */
    fun canStartRecord(rid: String): Boolean

    /**
     * 有一路录制结束、名额空出来了：让正在排队等录制的房间立刻重试，
     * 别等下一个探测周期（60 秒）才补录。
     */
    fun onRecordSlotFree() {}
}
