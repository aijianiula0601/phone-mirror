package com.phonemirror.app.net

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** 验证待发画面的替换与失效。无构造参数，按连接锁内的执行顺序模拟快慢不同的发送线程。 */
class FrameQueueTest {
    private val frames = FrameQueue()
    private val first = byteArrayOf(1)
    private val last = byteArrayOf(2)

    /** 发送慢时只排一个任务，取到最新帧。无参数、无返回值，取出后允许新的任务入队。 */
    @Test fun onlySendLatestFrame() {
        val task = checkNotNull(frames.offer(first))
        repeat(100) { assertNull(frames.offer(last)) }
        assertSame(last, frames.take(task))
        assertNull(frames.take(task))
        val next = checkNotNull(frames.offer(first))
        assertSame(first, frames.take(next))
    }

    /** 旋转、遮挡和截图失败后的旧任务不能抢走新画面。无参数、无返回值，恢复后只有一帧也能送达。 */
    @Test fun staleTaskCannotTakeFrameAfterReset() {
        val old = checkNotNull(frames.offer(first))
        frames.clear()
        assertNull(frames.take(old))
        val current = checkNotNull(frames.offer(last))
        assertNull(frames.take(old))
        assertSame(last, frames.take(current))
    }
}
