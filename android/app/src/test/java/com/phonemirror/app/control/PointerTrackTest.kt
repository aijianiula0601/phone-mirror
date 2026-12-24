package com.phonemirror.app.control

import com.phonemirror.app.net.PointerCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证拖动和滚轮的像素位置。无构造参数，用固定的屏幕尺寸和触摸阈值，不依赖真实设备。 */
class PointerTrackTest {
    private val begin = PointerCommand(PointerCommand.BEGIN, 0.5f, 0.3f, 0.5f, 0.32f)

    /** 拖动取绝对位置。无参数、无返回值，重复接收同一位置或换向时不能再次补偿阈值。 */
    @Test fun dragFollowsAbsolutePositionAcrossReversal() {
        val first = PointerCommand(PointerCommand.BEGIN, 0.5f, 0.4f, 0.5f, 0.46f)
        val track = PointerTrack(first, 501, 1001, 8)
        assertEquals(TouchPoint(250, 400), track.start)
        assertEquals(TouchPoint(250, 468), track.target)
        val move = first.copy(phase = PointerCommand.MOVE, x2 = 0.6f, y2 = 0.68f)
        repeat(2) { assertTrue(track.update(move)) }
        assertEquals(TouchPoint(300, 688), track.target)
        assertTrue(track.update(first.copy(phase = PointerCommand.END, y2 = 0.35f)))
        assertEquals(TouchPoint(250, 358), track.target)
    }

    /** 无参数、无返回值。边缘处补偿不能越界，松手时只沿次轴向屏内挪一个像素。 */
    @Test fun releaseKeepsScrollAxisAtScreenEdges() {
        val vertical = PointerTrack(PointerCommand(PointerCommand.BEGIN, 1f, 0.5f, 1f, 0f), 501, 1001, 8)
        assertEquals(TouchPoint(500, 0), vertical.target)
        assertEquals(TouchPoint(499, 0), vertical.releasePoint(vertical.target))
        val horizontal = PointerTrack(PointerCommand(PointerCommand.BEGIN, 0.5f, 1f, 1f, 1f), 501, 1001, 8)
        assertEquals(TouchPoint(500, 1000), horizontal.target)
        assertEquals(TouchPoint(500, 999), horizontal.releasePoint(horizontal.target))
    }

    /** 小滚动保留小数像素。无参数、无返回值，四次 1.25 像素应累计 5 像素，反向仍沿用最初阈值。 */
    @Test fun wheelAccumulatesFractionsAndCompensatesOnce() {
        val step = PointerCommand(PointerCommand.WHEEL, 0.25f, 0f, 0f, 0.00125f)
        val track = PointerTrack(step, 501, 1001, 8)
        assertEquals(TouchPoint(125, 350), track.start)
        repeat(3) { assertTrue(track.update(step)) }
        assertEquals(TouchPoint(125, 363), track.target)
        assertTrue(track.update(step.copy(y2 = -0.002f)))
        assertEquals(TouchPoint(125, 361), track.target)
        assertNull(track.flickEnd)
    }

    /** 无参数、无返回值。接近边缘时旧触点保持原位，下一段从安全位置接手本次增量。 */
    @Test fun wheelReanchorsWithoutConsumingRejectedStep() {
        val first = PointerCommand(PointerCommand.WHEEL, 0.5f, 1f, 0f, 0.2f)
        val track = PointerTrack(first, 501, 1001, 8)
        val step = first.copy(y2 = 0.1f)
        assertFalse(track.update(step))
        assertEquals(TouchPoint(250, 858), track.target)
        assertEquals(TouchPoint(250, 758), PointerTrack(step, 501, 1001, 8).target)
        assertTrue(track.update(step.copy(y2 = -0.1f)))
        assertEquals(TouchPoint(250, 758), track.target)
    }

    /** 无参数、无返回值。末次移动和松手同点仍有惯性，相同距离用时越短末速越高。 */
    @Test fun flickUsesRecentSpeedEvenWhenEndRepeatsLastMove() {
        val move = begin.copy(phase = PointerCommand.MOVE, y2 = 0.38f)
        val fast = PointerTrack(begin, 501, 1001, 8, 100)
        val slower = PointerTrack(begin, 501, 1001, 8, 100)
        fast.update(move, 136)
        slower.update(move, 172)
        assertNull(fast.flickEnd)
        fast.update(move.copy(phase = PointerCommand.END), 144)
        slower.update(move.copy(phase = PointerCommand.END), 180)
        val shortEnd = checkNotNull(slower.flickEnd)
        val longEnd = checkNotNull(fast.flickEnd)
        assertEquals(fast.target.x, longEnd.x)
        assertTrue(shortEnd.y > slower.target.y)
        assertTrue(longEnd.y > shortEnd.y)
    }

    /** 无参数、无返回值。慢拖、快拖后按住、最后回拉和突然减速都应停在目标位置。 */
    @Test fun slowDragPauseAndReversalBrakePrecisely() {
        val slow = PointerTrack(begin, 501, 1001, 8, 100)
        slow.update(begin.copy(phase = PointerCommand.END, y2 = 0.33f), 180)
        assertNull(slow.flickEnd)
        val move = begin.copy(phase = PointerCommand.MOVE, y2 = 0.5f)
        val end = move.copy(phase = PointerCommand.END)
        for ((command, time) in listOf(end to 230L, end.copy(y2 = 0.49f) to 144L, end.copy(y2 = 0.501f) to 180L)) {
            val track = PointerTrack(begin, 501, 1001, 8, 100)
            track.update(move, 136)
            track.update(command, time)
            assertNull(track.flickEnd)
        }
    }

    /** 无参数、无返回值。网络合并导致两个包同毫秒抵达时限制末速，横甩不能越过边缘。 */
    @Test fun coalescedFlickIsBoundedAndStaysOnItsAxis() {
        val track = PointerTrack(begin, 501, 1001, 8, 100)
        track.update(begin.copy(phase = PointerCommand.END, y2 = 0.1f), 100)
        val end = checkNotNull(track.flickEnd)
        assertEquals(track.target.x, end.x)
        assertTrue(track.target.y - end.y in 1..35)
        val sideways = begin.copy(x2 = 0.97f, y2 = begin.y1)
        val horizontal = PointerTrack(sideways, 501, 1001, 8, 100)
        horizontal.update(sideways.copy(phase = PointerCommand.END), 101)
        assertEquals(TouchPoint(500, horizontal.target.y), horizontal.flickEnd)
    }

    /** 无参数、无返回值。停留后只动一点不能把旧轨迹当成刚发生的快甩，保活包也不算新位移。 */
    @Test fun keepAliveAndStaleSamplesDoNotRestartMomentum() {
        val track = PointerTrack(begin, 501, 1001, 8, 100)
        val move = begin.copy(phase = PointerCommand.MOVE, y2 = 0.6f)
        track.update(move, 150)
        track.update(move, 5150)
        track.update(move.copy(phase = PointerCommand.END, y2 = 0.601f), 5151)
        assertNull(track.flickEnd)
    }
}
