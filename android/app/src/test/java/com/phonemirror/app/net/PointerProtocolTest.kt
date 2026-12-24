package com.phonemirror.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 验证 Mac 单指消息的格式与取值。无构造参数，固定样例独立于手机端编码实现。 */
class PointerProtocolTest {
    private val drag = byteArrayOf(1, 0x3e, -128, 0, 0, 0x3f, 0, 0, 0, 0x3f, 0x40, 0, 0, 0x3f, -128, 0, 0)

    /** 无参数、无返回值。用固定的大端字节核对四个拖动阶段、坐标顺序和滚轮的负增量。 */
    @Test fun readsMacBigEndianCoordinatesAndWheelDelta() {
        val phases = listOf(PointerCommand.BEGIN, PointerCommand.MOVE, PointerCommand.END, PointerCommand.CANCEL)
        phases.forEachIndexed { index, phase ->
            val packet = drag.copyOf().apply { this[0] = (index + 1).toByte() }
            assertEquals(PointerCommand(phase, 0.25f, 0.5f, 0.75f, 1f), Protocol.readPointer(packet))
        }
        val wheel = byteArrayOf(5, 0x3f, 0, 0, 0, 0x3e, -128, 0, 0, 0, 0, 0, 0, -66, 0, 0, 0)
        assertEquals(PointerCommand(PointerCommand.WHEEL, 0.5f, 0.25f, 0f, -0.125f), Protocol.readPointer(wheel))
        wheel[0] = PointerCommand.MOVE.toByte()
        assertNull(Protocol.readPointer(wheel))
    }

    /** 无参数、无返回值。拒绝截断、多余字节、未知阶段和落在合法范围外的浮点数。 */
    @Test fun rejectsMalformedPointerPackets() {
        assertNull(Protocol.readPointer(drag.copyOf(16)))
        assertNull(Protocol.readPointer(drag.copyOf(18)))
        for (phase in byteArrayOf(0, 6, -1)) assertNull(Protocol.readPointer(drag.copyOf().apply { this[0] = phase }))
        for (offset in 1..13 step 4) {
            val belowMinimum = if (offset == 13) -1.01f else -0.01f
            for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, belowMinimum, 1.01f)) {
                val payload = ByteBuffer.wrap(drag.copyOf()).order(ByteOrder.BIG_ENDIAN).putFloat(offset, invalid)
                assertNull(Protocol.readPointer(payload.array()))
                payload.put(0, PointerCommand.WHEEL.toByte())
                assertNull(Protocol.readPointer(payload.array()))
            }
        }
    }
}
