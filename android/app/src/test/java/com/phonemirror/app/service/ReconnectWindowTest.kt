package com.phonemirror.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证手机手动授权和限时重连。无构造参数，每个测试独立创建会话。
 * 通过推进模拟的单调时钟检查毫秒边界，不依赖系统时间或真实设备。
 */
class ReconnectWindowTest {
    private var now = 4_000L
    private val minute = 60_000L
    private val window = ReconnectWindow { now }

    /** 锁屏时按当前配置重新计时。无参数、无返回值，检查重复广播和旧网络回调不会延长时限。 */
    @Test fun lockRevokesTicketAndStartsOnlyOneDeadline() {
        window.configure(1)
        assertTrue(window.connect())
        val old = requireNotNull(window.sessionInfo()).substringBefore('\n')
        now += 2 * minute
        assertTrue(window.onScreenLocked())
        val cutoff = now + minute
        assertFalse(window.connected)
        assertFalse(window.connect(old))
        now += minute / 2
        window.waitForReconnect("连接已断开", intentional = false)
        assertFalse(window.onScreenLocked())
        assertEquals(cutoff, window.deadline)
        assertTrue(window.connect())
        assertEquals(0L, window.deadline)
        assertTrue(window.onScreenLocked())
        assertEquals(now + minute, window.deadline)
        now += minute
        assertFalse(window.propose())
    }

    /** 锁屏终止原电脑的自动恢复。无参数、无返回值，关闭重连时不允许用任何票据再连。 */
    @Test fun lockDuringNetworkRecoveryRespectsDisabledReconnect() {
        assertTrue(window.connect())
        val old = requireNotNull(window.sessionInfo()).substringBefore('\n')
        window.waitForReconnect("网络中断", intentional = false)
        assertTrue(window.onScreenLocked())
        assertFalse(window.recovering)
        assertFalse(window.connect(old))
        assertFalse(window.available())
    }

    /** 永久待机锁屏后仍允许重新配对。无参数、无返回值，旧票据与中途握手都必须撤销。 */
    @Test fun lockDuringPermanentRecoveryDropsPendingAndOriginalTickets() {
        window.configure(ReconnectSettings.PERMANENT)
        assertTrue(window.connect())
        val old = requireNotNull(window.sessionInfo()).substringBefore('\n')
        window.waitForReconnect("网络中断", intentional = false)
        assertTrue(window.propose())
        val pending = requireNotNull(window.sessionInfo()).substringBefore('\n')
        assertTrue(window.onScreenLocked())
        assertFalse(window.connect(old))
        assertFalse(window.connect(pending))
        assertEquals(0L, window.deadline)
        assertTrue(window.allowsLockedConnection())
        assertTrue(window.connect())
    }

    /** 验证默认关闭时，首次连接后只要断开就必须重新授权。无参数、无返回值。 */
    @Test fun intentionalDisconnectWithDefaultSettingsEndsAuthorization() {
        assertTrue(window.connect())
        window.waitForReconnect("电脑已断开", intentional = true)
        assertFalse(window.connected)
        assertFalse(window.connect())
        assertEquals("电脑已断开", window.endReason)
    }

    /** 验证首次等待不限时，最后一毫秒重连成功后可以持续投屏；下次断开重新计时。无参数、无返回值。 */
    @Test fun timeLimitAppliesOnlyWhileWaitingAfterAnInterruption() {
        window.configure(1)
        now += 2 * minute
        assertEquals(0L, window.deadline)
        assertTrue(window.connect())
        window.waitForReconnect("电脑已断开", intentional = true)
        now += minute - 1
        assertTrue(window.connect())
        assertEquals(0L, window.deadline)
        now += 2 * minute
        assertTrue(window.available())
        assertTrue(window.connected)
        window.waitForReconnect("电脑再次断开", intentional = true)
        assertEquals(now + minute, window.deadline)
    }

    /** 验证主动离开和重复的断线通知共用截止时间，到期的第一毫秒就拒绝连接，改设置也不会恢复。无参数、无返回值。 */
    @Test fun repeatedInterruptionKeepsDeadlineAndHandshakeRejectsAtExpiry() {
        window.configure(1)
        assertTrue(window.connect())
        window.waitForReconnect("电脑已主动离开", intentional = true)
        val cutoff = now + minute
        now += minute / 2
        window.waitForReconnect("电脑已断开", intentional = true)
        assertEquals(cutoff, window.deadline)
        now = cutoff
        assertFalse(window.connect())
        window.configure(10)
        assertFalse(window.available())
        assertFalse(window.connected)
    }

    /** 验证等待中延长或缩短时长都从原断线时刻计算，缩到已过期的时长即结束。无参数、无返回值。 */
    @Test fun durationChangesUseTheOriginalInterruptionTime() {
        window.configure(5)
        assertTrue(window.connect())
        val interruptedAt = now
        window.waitForReconnect("电脑已断开", intentional = true)
        now += 2 * minute
        window.configure(10)
        assertEquals(interruptedAt + 10 * minute, window.deadline)
        window.configure(1)
        assertFalse(window.connect())
    }

    /** 验证等待时关闭设置立即撤销授权，再打开也需手动开始。无参数、无返回值。 */
    @Test fun disablingReconnectWhileWaitingEndsAuthorization() {
        window.configure(10)
        assertTrue(window.connect())
        window.waitForReconnect("电脑已主动离开", intentional = true)
        window.configure(0)
        window.configure(10)
        assertFalse(window.connect())
    }

    /** 验证手机手动停止立即生效，随后到来的旧连接断线回调不能重新开启窗口。无参数、无返回值。 */
    @Test fun manualStopRevokesAccessDespiteLateDisconnect() {
        window.configure(10)
        assertTrue(window.connect())
        window.stop("手机已停止")
        window.waitForReconnect("电脑已断开", intentional = true)
        assertEquals("手机已停止", window.endReason)
        assertEquals(0L, window.deadline)
        assertFalse(window.connected)
        assertFalse(window.connect())
    }

    /** 意外断线不计时。设置关闭或随后改变都不接受其他电脑，几天后原票据仍可恢复。 */
    @Test fun networkLossReservesRecoveryForOriginalPeerUntilPhoneStops() {
        assertTrue(window.connect())
        val info = requireNotNull(window.sessionInfo()).split('\n')
        val ticket = info.first()
        assertEquals("0", info.last())
        window.waitForReconnect("网络中断", intentional = false)
        assertTrue(window.recovering)
        now += 7 * 24 * 60 * minute
        window.configure(1)
        assertEquals(0L, window.deadline)
        assertFalse(window.propose())
        assertFalse(window.connect())
        assertFalse(window.connect("wrong"))
        assertTrue(window.connect(ticket))
        assertFalse(window.recovering)
        assertEquals(ticket, window.sessionInfo()?.substringBefore('\n'))
        window.waitForReconnect("第二次中断", intentional = false)
        window.stop("手机已停止")
        assertFalse(window.connect(ticket))
    }

    /** 首个 ACK 前丢线不消耗授权，不清除主动离开的截止；已收到候选票据的电脑也可以接着确认。 */
    @Test fun unacknowledgedHandshakePreservesAuthorizationAndOriginalDeadline() {
        window.configure(5)
        assertTrue(window.connect())
        window.waitForReconnect("主动离开", intentional = true)
        val cutoff = window.deadline
        assertTrue(window.propose())
        val old = requireNotNull(window.sessionInfo()).substringBefore('\n')
        assertFalse(window.connected)
        assertEquals(cutoff, window.deadline)
        assertTrue(window.propose())
        val next = requireNotNull(window.sessionInfo()).substringBefore('\n')
        assertFalse(window.connect(old))
        assertTrue(window.connect(next))
        window.waitForReconnect("主动离开", intentional = true)
        assertTrue(window.propose())
        val expired = requireNotNull(window.sessionInfo()).substringBefore('\n')
        now = window.deadline
        assertFalse(window.connect(expired))
        assertFalse(window.propose())
    }

    /** 主动离开销毁旧票据。时限内可以普通配对，重新配对会产生独立的新票据。 */
    @Test fun intentionalLeaveRequiresFreshPairingAndIssuesANewTicket() {
        window.configure(10)
        assertTrue(window.connect())
        val old = requireNotNull(window.sessionInfo()).substringBefore('\n')
        window.waitForReconnect("主动离开", intentional = true)
        assertFalse(window.recovering)
        assertFalse(window.connect(old))
        assertTrue(window.connect())
        assertFalse(old == window.sessionInfo()?.substringBefore('\n'))
    }

    /** 永久排在 60 分钟之后，主动断开多次也不计时；手机明确停止后即失效。无参数、无返回值。 */
    @Test fun permanentAllowsRepeatedConnectionsWithoutDeadlineUntilStopped() {
        assertEquals(listOf(60, ReconnectSettings.PERMANENT), ReconnectSettings.durations.takeLast(2))
        assertFalse(window.allowsLockedConnection())
        window.configure(ReconnectSettings.PERMANENT)
        assertTrue(window.allowsLockedConnection())
        repeat(2) {
            assertTrue(window.connect())
            assertFalse(window.propose())
            window.waitForReconnect("电脑已断开", intentional = true)
            now += 365L * 24 * 60 * minute
            assertEquals(0L, window.deadline)
            assertTrue(window.allowsLockedConnection())
        }
        window.stop("手机已停止")
        window.configure(ReconnectSettings.PERMANENT)
        assertFalse(window.allowsLockedConnection())
        assertFalse(window.connect())
    }

    /** 从有限改为永久再改回分钟数时仍按原断开时刻到期。过期的握手不能借永久设置恢复。无参数、无返回值。 */
    @Test fun switchingToPermanentAndBackUsesOriginalDisconnectTime() {
        window.configure(5)
        assertTrue(window.connect())
        val disconnected = now
        window.waitForReconnect("主动断开", intentional = true)
        now += minute
        window.configure(ReconnectSettings.PERMANENT)
        assertEquals(0L, window.deadline)
        now += 5 * minute
        assertTrue(window.propose())
        val proposed = requireNotNull(window.sessionInfo()).substringBefore('\n')
        window.configure(10)
        assertEquals(disconnected + 10 * minute, window.deadline)
        now = window.deadline
        window.configure(ReconnectSettings.PERMANENT)
        assertFalse(window.connect(proposed))
        assertFalse(window.allowsLockedConnection())
    }

    /** 永久等待期间选择关闭立即撤销；模拟单调时钟从零开始以覆盖等待起点边界。无参数、无返回值。 */
    @Test fun disablingPermanentImmediatelyClosesTheWindow() {
        now = 0
        window.configure(ReconnectSettings.PERMANENT)
        assertTrue(window.connect())
        window.waitForReconnect("主动断开", intentional = true)
        window.configure(0)
        assertFalse(window.available())
        assertFalse(window.propose())
    }

    /** 永久模式下的意外掉线允许重新配对，未确认前不抢占原票据，换票后不能用旧票据恢复。无参数、无返回值。 */
    @Test fun permanentNetworkRecoveryKeepsTheOldTicketUntilFreshPairingSucceeds() {
        window.configure(ReconnectSettings.PERMANENT)
        assertTrue(window.connect())
        val original = requireNotNull(window.sessionInfo()).substringBefore('\n')
        window.waitForReconnect("网络中断", intentional = false)
        assertTrue(window.propose())
        val abandoned = requireNotNull(window.sessionInfo()).substringBefore('\n')
        assertFalse(abandoned == original)
        assertTrue(window.connect(original))
        assertFalse(window.connect(abandoned))

        window.waitForReconnect("网络中断", intentional = false)
        assertTrue(window.propose())
        val replacement = requireNotNull(window.sessionInfo()).substringBefore('\n')
        assertFalse(window.connect(abandoned))
        assertTrue(window.connect(replacement))
        window.waitForReconnect("网络中断", intentional = false)
        assertFalse(window.connect(original))
        assertTrue(window.connect(replacement))
    }

    /** 在永久模式候选票据尚未确认时恢复有限时长，网络中断仅允许原电脑继续。无参数、无返回值。 */
    @Test fun leavingPermanentDuringPairingReservesNetworkRecoveryForTheOriginalTicket() {
        window.configure(ReconnectSettings.PERMANENT)
        assertTrue(window.connect())
        val original = requireNotNull(window.sessionInfo()).substringBefore('\n')
        window.waitForReconnect("网络中断", intentional = false)
        assertTrue(window.propose())
        val proposed = requireNotNull(window.sessionInfo()).substringBefore('\n')
        window.configure(1)
        assertFalse(window.connect(proposed))
        assertFalse(window.connect())
        assertTrue(window.connect(original))
    }
}
