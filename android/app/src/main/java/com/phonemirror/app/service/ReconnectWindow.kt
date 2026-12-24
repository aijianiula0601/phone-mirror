package com.phonemirror.app.service

import java.util.UUID

/**
 * 管理一次手机手动开始的授权。参数 now 返回单调时钟毫秒数，票据和时限都只存在内存。
 * 锁屏或电脑主动离开后按设置重新配对。意外丢线保留原票据，选了永久也允许凭验证码重新配对。
 */
internal class ReconnectWindow(private val now: () -> Long) {
    private var minutes = 0
    /** 最近一次主动断开时间。永久等待也保留这个值，以便改回有限时长时重新计算。 */
    private var waitingSince: Long? = null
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

    /** 从 value 设置分钟数、关闭或永久。无返回值，主动断开后的修改从原断开时刻重算，过期后改设置不能复活授权。 */
    @Synchronized fun configure(value: Int) {
        if (!available()) return
        minutes = value
        if (recovering && value != ReconnectSettings.PERMANENT) candidate = null
        val since = waitingSince ?: return
        deadline = if (value == ReconnectSettings.PERMANENT) 0L else since + value * 60_000L
        if (value != ReconnectSettings.PERMANENT && now() >= deadline) stop("重连时间已结束，请在手机上重新开始投屏")
    }

    /** 无参数，返回当前永久授权是否允许锁屏时建立连接。画面和输入仍须遵守屏幕共享限制。 */
    @Synchronized fun allowsLockedConnection(): Boolean = minutes == ReconnectSettings.PERMANENT && available()

    /** 为已验证验证码的新握手生成候选票据。无参数，不改变截止时间；已有连接或授权不符时返回 false。 */
    @Synchronized fun propose(): Boolean {
        if (!available() || connected || (recovering && minutes != ReconnectSettings.PERMANENT)) return false
        candidate = UUID.randomUUID().toString()
        return true
    }

    /** 无参数。握手时返回候选票据，连接后返回已确认票据。第二行 0 表示不计时，票据不得持久化或记录。 */
    @Synchronized fun sessionInfo(): String? = (candidate ?: ticket)?.let { "$it\n0" }

    /** 检查发现或鉴权是否仍有效。无参数，返回 false 时本次授权已永久结束。 */
    @Synchronized fun available(): Boolean {
        if (deadline > 0 && now() >= deadline) stop("重连时间已到，请在手机上重新开始投屏")
        return endReason == null
    }

    /** 接受新配对或原会话恢复。参数 resume 是原电脑持有的票据；返回 false 时不改动截止和票据。 */
    @Synchronized fun connect(resume: String? = null): Boolean {
        if (!available() || connected) return false
        val originalPeer = recovering && resume != null && resume == ticket
        if (!originalPeer) {
            if (recovering && minutes != ReconnectSettings.PERMANENT) return false
            if (resume != null && resume != candidate) return false
            // 永久模式下，只有新握手成功才轮换票据；候选连接半途失败时原电脑仍可恢复。
            ticket = resume ?: UUID.randomUUID().toString()
        }
        candidate = null
        connected = true
        recovering = false
        waitingSince = null
        deadline = 0
        return true
    }

    /** 电脑断开后进入等待。reason 是停止提示，intentional 表示主动离开。锁屏已处理过则返回 false。 */
    @Synchronized fun waitForReconnect(reason: String, intentional: Boolean): Boolean {
        if (!available() || !connected) return false
        if (intentional) {
            waitForPairing(reason)
        } else {
            connected = false
            recovering = true
        }
        return true
    }

    /**
     * 锁屏时结束当前连接或网络恢复，返回是否开始处理本次断开。无参数。
     * 等待首次连接和已经开始的倒计时保持原样，重复广播与迟到的断线回调不能延长授权。
     */
    @Synchronized fun onScreenLocked(): Boolean {
        if (!available() || (!connected && !recovering)) return false
        waitForPairing("手机已锁屏，请解锁后重新开始投屏")
        return true
    }

    /** 撤销旧票据并按设置等待新配对。参数 reason 仅在关闭重连时使用，无返回值，调用方持有会话锁。 */
    private fun waitForPairing(reason: String) {
        connected = false
        recovering = false
        candidate = null
        ticket = null
        if (minutes == 0) {
            stop(reason)
            return
        }
        waitingSince = now()
        configure(minutes)
    }

    /** 撤销授权。参数 reason 给手机页面显示；旧票据、延迟断线回调和更改设置都不能重新授权。 */
    @Synchronized fun stop(reason: String) {
        if (endReason == null) endReason = reason
        ticket = null
        candidate = null
        waitingSince = null
        connected = false
        recovering = false
        deadline = 0
    }
}
