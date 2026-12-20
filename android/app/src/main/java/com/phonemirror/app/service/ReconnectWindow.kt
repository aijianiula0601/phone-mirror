package com.phonemirror.app.service

import java.util.UUID

/**
 * 管理一次手机手动开始的授权。参数 now 返回单调时钟毫秒数，票据和时限都只存在内存。
 * 电脑主动离开可按设置重新配对；意外丢线只接受原会话的票据。锁屏和通话不改变授权。
 */
internal class ReconnectWindow(private val now: () -> Long) {
    private var minutes = 0
    private var waitingSince = 0L
    private var ticket: String? = null
    private var candidate: String? = null
    @Volatile var deadline = 0L
        private set
    @Volatile var connected = false
        private set
    @Volatile var recovering = false
        private set
    @Volatile var endReason: String? = null
        private set

    /** 修改时限。参数 value 为分钟数；等待中从原断线时刻重算，已经到期的授权不会恢复。 */
    @Synchronized fun configure(value: Int) {
        if (!available()) return
        minutes = value
        if (deadline > 0) {
            deadline = waitingSince + minutes * 60_000L
            if (now() >= deadline) stop("重连时间已结束，请在手机上重新开始投屏")
        }
    }

    /** 在现有手机授权下为首个握手生成候选票据。返回 false 表示已有会话或期限已到；不改变等待时限。 */
    @Synchronized fun propose(): Boolean {
        if (!available() || connected || recovering) return false
        candidate = UUID.randomUUID().toString()
        return true
    }

    /** 返回活动或候选票据；第二行 0 表示同一会话在两个进程存活期间可恢复。禁止持久化或记录票据。 */
    @Synchronized fun sessionInfo(): String? = (ticket ?: candidate)?.let { "$it\n0" }

    /** 检查发现或鉴权是否仍有效。无参数，返回 false 时本次授权已永久结束。 */
    @Synchronized fun available(): Boolean {
        if (deadline > 0 && now() >= deadline) stop("重连时间已到，请在手机上重新开始投屏")
        return endReason == null
    }

    /** 接受新配对或原会话恢复。参数 resume 是原电脑持有的票据；返回 false 时不改动截止和票据。 */
    @Synchronized fun connect(resume: String? = null): Boolean {
        if (!available() || connected) return false
        if (recovering && (resume == null || resume != ticket)) return false
        if (!recovering && resume != null && resume != candidate) return false
        if (!recovering) ticket = resume ?: UUID.randomUUID().toString()
        candidate = null
        connected = true
        recovering = false
        deadline = 0
        return true
    }

    /** 电脑连接确实结束时进入等待。reason 是停止提示；intentional 只在电脑发送主动断开帧时为 true。 */
    @Synchronized fun waitForReconnect(reason: String, intentional: Boolean) {
        if (!available() || !connected) return
        connected = false
        recovering = !intentional
        if (recovering) {
            deadline = 0
            return
        }
        ticket = null
        if (minutes == 0) {
            stop(reason)
            return
        }
        waitingSince = now()
        deadline = waitingSince + minutes * 60_000L
    }

    /** 撤销授权。参数 reason 给手机页面显示；旧票据、延迟断线回调和更改设置都不能重新授权。 */
    @Synchronized fun stop(reason: String) {
        if (endReason == null) endReason = reason
        ticket = null
        candidate = null
        connected = false
        recovering = false
        deadline = 0
    }
}
